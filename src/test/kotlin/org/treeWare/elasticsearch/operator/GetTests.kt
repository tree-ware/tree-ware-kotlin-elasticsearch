package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.json.JsonData
import com.fasterxml.jackson.databind.ObjectMapper
import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.elasticsearch.testutil.FakeElasticsearchTransport
import org.treeWare.elasticsearch.testutil.searchResponse
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.assertMatchesJson
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.encoder.EncodePasswords
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val ROOT_INDEX = "org.tree_ware.test.address_book.main__address_book_root"
private const val PERSON_INDEX = "org.tree_ware.test.address_book.main__address_book_person"
private const val KEYLESS_INDEX = "org.tree_ware.test.address_book.keyless__keyless"
private const val KEYLESS_CHILD_INDEX = "org.tree_ware.test.address_book.keyless__keyless_child"
private const val KEYED_CHILD_INDEX = "org.tree_ware.test.address_book.keyless__keyed_child"

private const val PERSON_ID = "cc477201-48ec-4367-83a4-7fdbd92f8a6f"
private const val PERSON_PATH = "/persons/$PERSON_ID"
private const val KEYLESS_PATH = "$PERSON_PATH/keyless"
private const val KEYLESS_CHILD_PATH = "$KEYLESS_PATH/keyless_child"
private const val KEYED_CHILD_PATH = "$KEYLESS_PATH/keyed_child/keyed grandchild"

private val objectMapper = ObjectMapper()

class GetTests {
    @Test
    fun `get combines hits from multiple indices into one response tree`() {
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(
                listOf(
                    hit(ROOT_INDEX, "/", mapOf(ENTITY_PATH_FIELD_NAME to "/", "name" to "Super Heroes")),
                    hit(
                        PERSON_INDEX, PERSON_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to PERSON_PATH,
                            "id" to PERSON_ID,
                            "first_name" to "Clark",
                            "last_name" to "Kent",
                            "is_hero" to false
                        )
                    ),
                    hit(
                        KEYLESS_INDEX, KEYLESS_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to KEYLESS_PATH,
                            "name" to "Clark's keyless data"
                        )
                    ),
                    hit(
                        KEYLESS_CHILD_INDEX, KEYLESS_CHILD_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to KEYLESS_CHILD_PATH,
                            "name" to "keyless grandchild"
                        )
                    ),
                    hit(
                        KEYED_CHILD_INDEX, KEYED_CHILD_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to KEYED_CHILD_PATH,
                            "name" to "keyed grandchild",
                            "other" to 42
                        )
                    )
                )
            )
        }
        val client = ElasticsearchClient(transport)
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)

        val response = get("Clark", client, responseModel)

        assertEquals(Response.Success, response)
        // Hits from 5 indices (root, set entity, single compositions with and
        // without keys) combine into one tree by `entity_path_`.
        assertMatchesJson(responseModel, "model/es_get_response_combined.json", EncodePasswords.ALL)

        // The search runs `query_string` (`q`) against all indices (`_all`).
        val searchRequest = assertIs<SearchRequest>(transport.requests.single())
        assertEquals(listOf("_all"), searchRequest.index())
        assertEquals("Clark", searchRequest.q())
    }

    @Test
    fun `get with empty search result returns success with untouched response`() {
        val transport = FakeElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)

        assertEquals(Response.Success, get("nobody", client, responseModel))

        assertTrue(responseModel.fields.isEmpty())
        assertIs<SearchRequest>(transport.requests.single())
    }

    @Test
    fun `get returns client error for hit missing entity_path_`() {
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(listOf(hit(PERSON_INDEX, "orphan-1", mapOf("first_name" to "Orphan"))))
        }
        val client = ElasticsearchClient(transport)

        val response = get("Orphan", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals("orphan-1", error.path)
        assertTrue(error.error.contains(ENTITY_PATH_FIELD_NAME), "Missing field name: ${error.error}")
    }

    @Test
    fun `get returns client error for hit with undecodable field value`() {
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(
                listOf(
                    hit(
                        PERSON_INDEX, PERSON_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to PERSON_PATH,
                            "id" to PERSON_ID,
                            "is_hero" to "not-a-boolean"
                        )
                    )
                )
            )
        }
        val client = ElasticsearchClient(transport)

        val response = get("Clark", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals(PERSON_PATH, error.path)
        assertTrue(error.error.contains("is_hero"), "Missing field name: ${error.error}")
    }

    @Test
    fun `get applies valid hits even when another hit fails`() {
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(
                listOf(
                    hit(ROOT_INDEX, "/", mapOf(ENTITY_PATH_FIELD_NAME to "/", "name" to "Super Heroes")),
                    hit(PERSON_INDEX, "orphan-1", mapOf("first_name" to "Orphan"))
                )
            )
        }
        val client = ElasticsearchClient(transport)
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)

        val response = get("Heroes", client, responseModel)

        assertIs<Response.ErrorList>(response)
        // The valid root hit is still applied.
        assertMatchesJson(responseModel, "model/es_get_response_root_only.json", EncodePasswords.ALL)
    }

    @Test
    fun `get maps transport failures to server error`() {
        val transport = FakeElasticsearchTransport(failure = IOException("connection refused"))
        val client = ElasticsearchClient(transport)

        val response = get("Clark", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.SERVER_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals("", error.path)
        assertTrue(error.error.contains("connection refused"), "Missing cause: ${error.error}")
        assertEquals(emptyList(), transport.requests)
    }

    @Test
    fun `get maps ElasticsearchException to client error for 4xx status`() {
        val transport = FakeElasticsearchTransport(
            failure = elasticsearchException(400, "failed to parse query")
        )
        val client = ElasticsearchClient(transport)

        val response = get("Clark", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals("", error.path)
        assertTrue(error.error.contains("failed to parse query"), "Missing reason: ${error.error}")
    }

    @Test
    fun `get maps ElasticsearchException to server error for 5xx status`() {
        val transport = FakeElasticsearchTransport(
            failure = elasticsearchException(503, "shard unavailable")
        )
        val client = ElasticsearchClient(transport)

        val response = get("Clark", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.SERVER_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals("", error.path)
        assertTrue(error.error.contains("shard unavailable"), "Missing reason: ${error.error}")
    }

    @Test
    fun `get logs search only when logRequests is true`() {
        val logged = captureOutput {
            val transport = FakeElasticsearchTransport()
            get("Clark", ElasticsearchClient(transport), MutableEntityModel(addressBookRootEntityMeta, null), logRequests = true)
        }
        assertTrue(logged.contains("Clark"), "Missing search string: $logged")

        val unlogged = captureOutput {
            val transport = FakeElasticsearchTransport()
            get("Clark", ElasticsearchClient(transport), MutableEntityModel(addressBookRootEntityMeta, null))
        }
        assertTrue(!unlogged.contains("Search"), "Must not log by default: $unlogged")
    }

    /** Builds an [ElasticsearchException] carrying the given HTTP status and reason. */
    private fun elasticsearchException(status: Int, reason: String): ElasticsearchException {
        val errorResponse = ErrorResponse.of { builder ->
            builder.status(status).error { error -> error.type("simulated").reason(reason) }
            builder
        }
        return ElasticsearchException("simulated search failure", errorResponse)
    }
}

/** Builds a search hit for the given index, id and `_source` map. */
private fun hit(index: String, id: String, source: Map<String, Any?>): Hit<JsonData> =
    Hit.of { builder ->
        builder.index(index).id(id).source(JsonData.fromJson(objectMapper.writeValueAsString(source)))
        builder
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
