package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.elasticsearch.operator.DocumentRequests
import org.treeWare.elasticsearch.testutil.FakeElasticsearchTransport
import org.treeWare.elasticsearch.testutil.decodeSetModel
import org.treeWare.elasticsearch.testutil.elasticsearchException
import org.treeWare.elasticsearch.testutil.operationId
import org.treeWare.elasticsearch.testutil.operationIndex
import org.treeWare.elasticsearch.testutil.operationType
import org.treeWare.elasticsearch.testutil.toSuccessItem
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.Response
import org.treeWare.model.random.addressBookTrees
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Random per-item HTTP statuses (success below 400, failures at/above). */
private fun statusLists(): Arb<List<Int>> = arbitrary { rs ->
    List(rs.random.nextInt(1, 10)) { rs.random.nextInt(200, 600) }
}

/** Random request-level HTTP error statuses (4xx/5xx, as carried by `ElasticsearchException`). */
private fun errorStatusLists(): Arb<List<Int>> = arbitrary { rs ->
    List(rs.random.nextInt(1, 10)) { rs.random.nextInt(400, 600) }
}

/** Random failure reasons (printable ASCII, possibly blank to exercise the `status` fallback). */
private fun reasonLists(): Arb<List<String>> = arbitrary { rs ->
    List(rs.random.nextInt(1, 10)) { randomReason(rs.random) }
}

private fun randomReason(random: kotlin.random.Random): String {
    val length = random.nextInt(0, 24)
    val codepoints = ('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf(' ', '-', '_')
    return (1..length).map { codepoints.random(random) }.joinToString("")
}

/** Random document-operation lists for `toBulkRequest` preservation checks. */
private fun operationLists(): Arb<List<DocumentOperation>> = arbitrary { rs ->
    val random = rs.random
    List(random.nextInt(0, 8)) {
        val index = "test_index_${random.nextInt(0, 4)}"
        val path = "/persons/f5f9b1a2-0000-4000-8000-0000000000${random.nextInt(10, 99)}"
        when (random.nextInt(0, 3)) {
            0 -> DocumentOperation.Create(index, path, mapOf("first_name" to "Name${random.nextInt(0, 1000)}"))
            1 -> DocumentOperation.Update(index, path, mapOf("first_name" to "Updated${random.nextInt(0, 1000)}"))
            else -> DocumentOperation.Delete(index, path)
        }
    }
}

/** Answers bulk requests with per-item statuses cycled from [statuses] (reasons from [reasons]). */
private fun failingBulkHandler(statuses: List<Int>, reasons: List<String>): (BulkRequest) -> BulkResponse =
    { request ->
        val operations = request.operations()
        val failed = operations.mapIndexed { i, _ -> statuses[i % statuses.size] >= 400 }.any { it }
        BulkResponse.of { builder ->
            builder.errors(failed).took(1L)
            builder.items(operations.mapIndexed { i, operation ->
                val status = statuses[i % statuses.size]
                if (status < 400) operation.toSuccessItem()
                else {
                    val reason = reasons[i % reasons.size]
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

class SetProperties {
    @Test
    fun `per-item statuses map to the correct error code and paths`() = runTest {
        checkAll(iterations = 50, statusLists(), reasonLists()) { statuses, reasons ->
            val transport = FakeElasticsearchTransport()
            transport.bulkHandler = failingBulkHandler(statuses, reasons)
            val client = ElasticsearchClient(transport)
            val model = decodeSetModel("es_set_mixed.json")
            val operations = createDocumentRequests(model).operations
            val response = set(model, client)

            val failedIndices = operations.indices.filter { statuses[it % statuses.size] >= 400 }
            if (failedIndices.isEmpty()) assertEquals(Response.Success, response)
            else {
                val errorList = assertIs<Response.ErrorList>(response)
                val dominatedByServer = failedIndices.any { statuses[it % statuses.size] in 500..599 }
                assertEquals(
                    if (dominatedByServer) ErrorCode.SERVER_ERROR else ErrorCode.CLIENT_ERROR,
                    errorList.errorCode
                )
                assertEquals(failedIndices.size, errorList.errorList.size)
                assertEquals(
                    failedIndices.map { operations[it].entityPath },
                    errorList.errorList.map { it.path }
                )
            }
        }
    }

    @Test
    fun `errors without failed items is still success`() = runTest {
        checkAll(iterations = 20, operationLists()) { operations ->
            if (operations.isEmpty()) return@checkAll
            val transport = FakeElasticsearchTransport()
            transport.bulkHandler = { request ->
                BulkResponse.of { builder ->
                    builder.errors(true).took(1L)
                    builder.items(request.operations().map { it.toSuccessItem() })
                    builder
                }
            }
            val response = set(decodeSetModel("es_set_mixed.json"), ElasticsearchClient(transport))
            assertEquals(Response.Success, response)
        }
    }

    @Test
    fun `request-level failures map by status`() = runTest {
        // `ElasticsearchException` carries an HTTP error status (4xx/5xx); other
        // statuses never occur at the request level, so they are not generated.
        checkAll(iterations = 50, errorStatusLists(), reasonLists()) { statuses, reasons ->
            val status = statuses.first()
            val reason = reasons.first()
            val failure = if (status % 2 == 0) IOException(reason.ifBlank { "transport error" })
            else elasticsearchException(status, reason)
            val transport = FakeElasticsearchTransport(failure = failure)
            val response = set(decodeSetModel("es_set_mixed.json"), ElasticsearchClient(transport))

            val errorList = assertIs<Response.ErrorList>(response)
            val expectedCode = when (failure) {
                is IOException -> ErrorCode.SERVER_ERROR
                else -> if (status in 400..499) ErrorCode.CLIENT_ERROR else ErrorCode.SERVER_ERROR
            }
            assertEquals(expectedCode, errorList.errorCode)
            assertEquals(listOf(""), errorList.errorList.map { it.path })
            assertEquals(emptyList(), transport.requests)
        }
    }

    @Test
    fun `toBulkRequest preserves count order and identity`() = runTest {
        checkAll(iterations = 50, operationLists()) { operations ->
            val bulkRequest = toBulkRequest(operations)
            val bulkOperations = bulkRequest.operations()
            assertEquals(operations.size, bulkOperations.size)
            operations.zip(bulkOperations).forEach { (expected, actual) ->
                val actualKind = actual._kind()
                when (expected) {
                    is DocumentOperation.Create -> assertEquals(
                        co.elastic.clients.elasticsearch.core.bulk.BulkOperation.Kind.Index, actualKind
                    )
                    is DocumentOperation.Update -> assertEquals(
                        co.elastic.clients.elasticsearch.core.bulk.BulkOperation.Kind.Update, actualKind
                    )
                    is DocumentOperation.Delete -> assertEquals(
                        co.elastic.clients.elasticsearch.core.bulk.BulkOperation.Kind.Delete, actualKind
                    )
                }
                assertEquals(expected.index, actual.operationIndex())
                assertEquals(expected.entityPath, actual.operationId())
            }
        }
    }

    @Test
    fun `models without set aux produce no operations and no requests`() = runTest {
        // `addressBookTrees` generates aux-free trees covering every field type.
        checkAll(iterations = 20, addressBookTrees()) { tree ->
            assertEquals(DocumentRequests(emptyList(), emptyList()), createDocumentRequests(tree))
            val transport = FakeElasticsearchTransport()
            assertEquals(Response.Success, set(tree, ElasticsearchClient(transport)))
            assertEquals(emptyList(), transport.requests)
        }
    }

}
