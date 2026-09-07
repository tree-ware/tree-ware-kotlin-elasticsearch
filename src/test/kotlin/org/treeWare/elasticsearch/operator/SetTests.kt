package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import org.treeWare.elasticsearch.testutil.FakeElasticsearchTransport
import org.treeWare.elasticsearch.testutil.operationId
import org.treeWare.elasticsearch.testutil.operationIndex
import org.treeWare.elasticsearch.testutil.operationType
import org.treeWare.elasticsearch.testutil.toNormalizedJson
import org.treeWare.elasticsearch.testutil.toSuccessItem
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.decodeJsonFileIntoEntity
import org.treeWare.model.decoder.stateMachine.MultiAuxDecodingStateMachineFactory
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.set.aux.SET_AUX_NAME
import org.treeWare.model.operator.set.aux.SetAuxStateMachine
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val CREATED_PERSON_PATH = "/persons/d5f9b1a2-0000-4000-8000-000000000001"
private const val DELETED_PERSON_PATH = "/persons/a8aacf55-7810-4b43-afe5-4344f25435fd"
private const val UPDATED_PERSON_PATH = "/persons/cc477201-48ec-4367-83a4-7fdbd92f8a6f"

class SetTests {
    private val auxDecodingFactory =
        MultiAuxDecodingStateMachineFactory(SET_AUX_NAME to { SetAuxStateMachine(it) })

    @Test
    fun `set bulk request matches golden file`() {
        val transport = FakeElasticsearchTransport()
        val client = ElasticsearchClient(transport)

        assertEquals(Response.Success, set(decodeSetModel("es_set_mixed.json"), client))

        // One `_bulk` request per `set()` call. The golden file pins operation
        // order (deletes before creates/updates), op types, index/id mapping,
        // full document content (`entity_path_` in creates) and partial
        // sources in updates (no keys, no `entity_path_`).
        val bulkRequest = assertIs<BulkRequest>(transport.requests.single())
        val actual = toNormalizedJson(bulkRequest)
        val expected = this::class.java.classLoader
            .getResource("elasticsearch/bulk/es_set_mixed_bulk.json")?.readText()
            ?: throw IllegalStateException("Missing golden resource: elasticsearch/bulk/es_set_mixed_bulk.json")
        assertEquals(expected, actual)
    }

    @Test
    fun `set with model without set aux issues no requests`() {
        val transport = FakeElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        val model = MutableEntityModel(addressBookRootEntityMeta, null)
        decodeJsonFileIntoEntity("model/address_book_1.json", entity = model)

        assertEquals(Response.Success, set(model, client))

        assertEquals(emptyList(), transport.requests)
    }

    @Test
    fun `set maps 4xx per-item failures to client error`() {
        val transport = FakeElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        transport.bulkHandler = failingBulkHandler(
            UPDATED_PERSON_PATH to (400 to "document missing")
        )

        val response = set(decodeSetModel("es_set_mixed.json"), client)

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals(UPDATED_PERSON_PATH, error.path)
        assertTrue(error.error.contains("update"), "Missing action: ${error.error}")
        assertTrue(error.error.contains("document missing"), "Missing reason: ${error.error}")
    }

    @Test
    fun `set maps 5xx per-item failures to server error`() {
        val transport = FakeElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        transport.bulkHandler = failingBulkHandler(
            UPDATED_PERSON_PATH to (503 to "shard unavailable")
        )

        val response = set(decodeSetModel("es_set_mixed.json"), client)

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.SERVER_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals(UPDATED_PERSON_PATH, error.path)
        assertTrue(error.error.contains("shard unavailable"), "Missing reason: ${error.error}")
    }

    @Test
    fun `set maps mixed 4xx and 5xx failures to server error`() {
        val transport = FakeElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        transport.bulkHandler = failingBulkHandler(
            DELETED_PERSON_PATH to (400 to "mapper parsing exception"),
            UPDATED_PERSON_PATH to (503 to "shard unavailable")
        )

        val response = set(decodeSetModel("es_set_mixed.json"), client)

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.SERVER_ERROR, errorList.errorCode)
        assertEquals(2, errorList.errorList.size)
        assertEquals(
            listOf(DELETED_PERSON_PATH, UPDATED_PERSON_PATH),
            errorList.errorList.map { it.path }
        )
    }

    @Test
    fun `set treats bulk response without per-item errors as success`() {
        val transport = FakeElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        // `errors=true` but no failed items: nothing to report.
        transport.bulkHandler = { request ->
            BulkResponse.of { builder ->
                builder.errors(true).took(1L)
                builder.items(request.operations().map { it.toSuccessItem() })
                builder
            }
        }

        assertEquals(Response.Success, set(decodeSetModel("es_set_mixed.json"), client))
    }

    @Test
    fun `set maps transport failures to server error`() {
        val transport = FakeElasticsearchTransport(failure = IOException("connection refused"))
        val client = ElasticsearchClient(transport)

        val response = set(decodeSetModel("es_set_mixed.json"), client)

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.SERVER_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals("", error.path)
        assertTrue(error.error.contains("connection refused"), "Missing cause: ${error.error}")
        assertEquals(emptyList(), transport.requests)
    }

    @Test
    fun `set maps ElasticsearchException to client error for 4xx status`() {
        val transport = FakeElasticsearchTransport(
            failure = elasticsearchException(400, "invalid bulk request")
        )
        val client = ElasticsearchClient(transport)

        val response = set(decodeSetModel("es_set_mixed.json"), client)

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals("", error.path)
        assertTrue(error.error.contains("invalid bulk request"), "Missing reason: ${error.error}")
    }

    @Test
    fun `set maps ElasticsearchException to server error for 5xx status`() {
        val transport = FakeElasticsearchTransport(
            failure = elasticsearchException(503, "shard unavailable")
        )
        val client = ElasticsearchClient(transport)

        val response = set(decodeSetModel("es_set_mixed.json"), client)

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.SERVER_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals("", error.path)
        assertTrue(error.error.contains("shard unavailable"), "Missing reason: ${error.error}")
    }

    @Test
    fun `set logs bulk operations only when logRequests is true`() {
        val loggedPaths = captureOutput {
            val transport = FakeElasticsearchTransport()
            set(decodeSetModel("es_set_mixed.json"), ElasticsearchClient(transport), logRequests = true)
        }
        assertTrue(loggedPaths.contains(DELETED_PERSON_PATH), "Missing delete log: $loggedPaths")
        assertTrue(loggedPaths.contains(CREATED_PERSON_PATH), "Missing create log: $loggedPaths")
        assertTrue(loggedPaths.contains(UPDATED_PERSON_PATH), "Missing update log: $loggedPaths")

        val unloggedPaths = captureOutput {
            val transport = FakeElasticsearchTransport()
            set(decodeSetModel("es_set_mixed.json"), ElasticsearchClient(transport))
        }
        assertTrue(!unloggedPaths.contains("Bulk operation"), "Must not log by default: $unloggedPaths")
    }

    /**
     * Answers bulk requests with per-item failures for the given entity paths
     * (each to its HTTP status and reason) and success items for the rest.
     */
    private fun failingBulkHandler(vararg failures: Pair<String, Pair<Int, String>>): (BulkRequest) -> BulkResponse {
        val failuresById = failures.toMap()
        return { request ->
            BulkResponse.of { builder ->
                builder.errors(true).took(1L)
                builder.items(request.operations().map { operation ->
                    val failure = failuresById[operation.operationId()]
                    if (failure == null) operation.toSuccessItem()
                    else {
                        val (status, reason) = failure
                        BulkResponseItem.of { item ->
                            item.operationType(operation.operationType())
                                .index(operation.operationIndex())
                                .id(operation.operationId())
                                .status(status)
                                .error { error -> error.type("simulated").reason(reason) }
                            item
                        }
                    }
                })
                builder
            }
        }
    }

    /** Builds an [ElasticsearchException] carrying the given HTTP status and reason. */
    private fun elasticsearchException(status: Int, reason: String): ElasticsearchException {
        val errorResponse = ErrorResponse.of { builder ->
            builder.status(status).error { error -> error.type("simulated").reason(reason) }
            builder
        }
        return ElasticsearchException("simulated bulk failure", errorResponse)
    }

    private fun decodeSetModel(inputFile: String): EntityModel {
        val model = MutableEntityModel(addressBookRootEntityMeta, null)
        decodeJsonFileIntoEntity(
            "model/$inputFile",
            multiAuxDecodingStateMachineFactory = auxDecodingFactory,
            entity = model
        )
        return model
    }
}

/** Runs [block] with stdout and stderr captured, returning everything written. */
private fun captureOutput(block: () -> Unit): String {
    val originalOut = System.out
    val originalErr = System.err
    val buffer = ByteArrayOutputStream()
    val stream = PrintStream(buffer)
    System.setOut(stream)
    System.setErr(stream)
    try {
        block()
    } finally {
        System.setOut(originalOut)
        System.setErr(originalErr)
    }
    return buffer.toString(Charsets.UTF_8)
}
