package org.treeWare.elasticsearch.operator

import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.elasticsearch.operator.DocumentRequests
import org.treeWare.elasticsearch.testutil.DocumentTestUtils
import org.treeWare.elasticsearch.testutil.decodeSetModel
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.decodeJsonFileIntoEntity
import kotlin.test.Test
import kotlin.test.assertEquals

/** Set-model inputs (in `src/test/resources/model/`) covered by document-operation golden files. */
internal val SET_INPUT_FILES = listOf(
    "es_set_create.json",
    "es_set_update.json",
    "es_set_delete.json",
    "es_set_create_keyless.json",
    "es_set_mixed.json"
)

class CreateDocumentRequestsTests {
    @Test
    fun `Document operations match golden files`() {
        SET_INPUT_FILES.forEach { inputFile ->
            val operations = generateFor(inputFile)
            val actual = DocumentTestUtils.toNormalizedJson(operations)
            val resourcePath = "elasticsearch/documents/" + inputFile.replace(".json", "_documents.json")
            val expected = this::class.java.classLoader.getResource(resourcePath)?.readText()
                ?: throw IllegalStateException("Missing golden resource: $resourcePath")
            assertEquals(expected, actual, "Mismatch in document operations for input: $inputFile")
        }
    }

    @Test
    fun `Model without set aux produces no operations`() {
        val model = MutableEntityModel(addressBookRootEntityMeta, null)
        decodeJsonFileIntoEntity("model/address_book_1.json", entity = model)
        assertEquals(DocumentRequests(emptyList(), emptyList()), createDocumentRequests(model))
    }

    private fun generateFor(inputFile: String): List<DocumentOperation> =
        createDocumentRequests(decodeSetModel(inputFile)).operations
}
