package org.treeWare.elasticsearch.testutil

import co.elastic.clients.elasticsearch.ElasticsearchClient
import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.elasticsearch.operator.toBulkRequest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Contract tests for [InMemoryElasticsearchTransport] itself (not for the
 * operators): they pin the fake's document-store semantics so operator
 * property tests can rely on them.
 */
class InMemoryElasticsearchTransportTests {
    @Test
    fun `updates deep-merge nested objects`() {
        val transport = InMemoryElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        val key = "org.tree_ware.test.address_book.main__address_book_person" to
            "/persons/cc477201-48ec-4367-83a4-7fdbd92f8a6f"
        client.bulk(
            toBulkRequest(
                listOf(
                    DocumentOperation.Create(
                        key.first, key.second, mapOf(
                            ENTITY_PATH_FIELD_NAME to key.second,
                            "top" to "old",
                            "nested" to mapOf("kept" to 1, "replaced" to 2)
                        )
                    )
                )
            )
        )
        client.bulk(
            toBulkRequest(
                listOf(
                    DocumentOperation.Update(
                        key.first, key.second, mapOf(
                            "top" to "new",
                            "nested" to mapOf("replaced" to 3)
                        )
                    )
                )
            )
        )

        assertEquals(
            mapOf("kept" to 1, "replaced" to 3),
            transport.documents[key]?.get("nested")
        )
        assertEquals("new", transport.documents[key]?.get("top"))
    }

    @Test
    fun `updates and deletes of missing documents report 404 items`() {
        val transport = InMemoryElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        val missing = "org.tree_ware.test.address_book.main__address_book_person" to "/persons/missing"
        val bulkResponse = client.bulk(
            toBulkRequest(
                listOf(
                    DocumentOperation.Update(missing.first, missing.second, mapOf("first_name" to "Ghost")),
                    DocumentOperation.Delete(missing.first, missing.second)
                )
            )
        )

        assertEquals(true, bulkResponse.errors())
        assertEquals(listOf(404, 404), bulkResponse.items().map { it.status() })
        assertEquals(emptyMap(), transport.documents)
    }
}
