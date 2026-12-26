package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import kotlinx.coroutines.test.runTest
import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.elasticsearch.testutil.FakeElasticsearchTransport
import org.treeWare.elasticsearch.testutil.captureOutput
import org.treeWare.elasticsearch.testutil.decodeSetModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SetTests {
    @Test
    fun `document requests put deletes before creates and updates`() = runTest {
        listOf(
            "es_set_create.json",
            "es_set_update.json",
            "es_set_delete.json",
            "es_set_create_keyless.json",
            "es_set_mixed.json"
        ).forEach { inputFile ->
            val operations = createDocumentRequests(decodeSetModel(inputFile)).operations
            val firstNonDelete = operations.indexOfFirst { it !is DocumentOperation.Delete }
            val lastDelete = operations.indexOfLast { it is DocumentOperation.Delete }
            assertTrue(
                lastDelete == -1 || firstNonDelete == -1 || lastDelete < firstNonDelete,
                "Deletes must precede creates/updates in $inputFile"
            )
            operations.forEach { operation ->
                assertTrue(operation.index.isNotBlank(), "Blank index in $inputFile")
                assertTrue(operation.entityPath.isNotBlank(), "Blank entity path in $inputFile")
                when (operation) {
                    is DocumentOperation.Create ->
                        assertEquals(operation.entityPath, operation.source["entity_path_"])
                    is DocumentOperation.Update ->
                        assertTrue(!operation.partialSource.containsKey("entity_path_"))
                    is DocumentOperation.Delete -> Unit
                }
            }
        }
    }

    @Test
    fun `bulk logging honors logRequests`() {
        listOf("es_set_mixed.json", "es_set_create.json").forEach { inputFile ->
            val logged = captureOutput {
                set(decodeSetModel(inputFile), ElasticsearchClient(FakeElasticsearchTransport()), logRequests = true)
            }
            assertTrue(logged.contains("Bulk operation"), "Missing bulk log for $inputFile: $logged")
            val unlogged = captureOutput {
                set(decodeSetModel(inputFile), ElasticsearchClient(FakeElasticsearchTransport()))
            }
            assertTrue(!unlogged.contains("Bulk operation"), "Must not log by default for $inputFile")
        }
    }
}
