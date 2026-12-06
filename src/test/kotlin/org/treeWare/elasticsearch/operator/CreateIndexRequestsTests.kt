package org.treeWare.elasticsearch.operator

import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.elasticsearch.index.getIndexName
import org.treeWare.elasticsearch.testutil.JsonTestUtils
import org.treeWare.elasticsearch.testutil.delegateRegistries
import org.treeWare.elasticsearch.testutil.mappingDelegates
import org.treeWare.metaModel.addressBookMetaModel
import org.treeWare.metaModel.getFullName
import org.treeWare.metaModel.traversal.AbstractLeader1MetaModelVisitor
import org.treeWare.metaModel.traversal.metaModelForEach
import org.treeWare.model.core.EntityModel
import org.treeWare.model.traversal.TraversalAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class EntityMetaCollector : AbstractLeader1MetaModelVisitor<TraversalAction>(TraversalAction.CONTINUE) {
    val entityMetas = mutableListOf<EntityModel>()
    override fun visitEntityMeta(leaderEntityMeta1: EntityModel): TraversalAction {
        entityMetas.add(leaderEntityMeta1)
        return TraversalAction.CONTINUE
    }
}

private fun addressBookEntityMetas(): List<EntityModel> {
    val collector = EntityMetaCollector()
    metaModelForEach(addressBookMetaModel, collector)
    return collector.entityMetas
}

class CreateIndexRequestsTests {
    @Test
    fun `Create index requests for all entities in meta-model`() {
        // Generate index requests
        val indexRequests = createIndexRequests(addressBookMetaModel)

        // Hard-coded list of expected index names based on the JSON files used by addressBookMetaModel
        val expectedIndexNames = listOf(
            // From org.tree_ware.test.address_book.main package
            "org.tree_ware.test.address_book.main__address_book_root",
            "org.tree_ware.test.address_book.main__address_book_settings",
            "org.tree_ware.test.address_book.main__advanced_settings",
            "org.tree_ware.test.address_book.main__address_book_person",
            "org.tree_ware.test.address_book.main__group",
            "org.tree_ware.test.address_book.main__address_book_relation",
            "org.tree_ware.test.address_book.main__hero_details",

            // From org.tree_ware.test.address_book.city package
            "org.tree_ware.test.address_book.city__address_book_city",
            "org.tree_ware.test.address_book.city__address_book_city_info",

            // From org.tree_ware.test.address_book.club package
            "org.tree_ware.test.address_book.club__address_book_club",

            // From org.tree_ware.test.address_book.keyless package
            "org.tree_ware.test.address_book.keyless__keyless",
            "org.tree_ware.test.address_book.keyless__keyless_child",
            "org.tree_ware.test.address_book.keyless__keyed_child",

            // From org.tree_ware.meta_model.geo package
            "org.tree_ware.meta_model.geo__point"
        )

        // Verify the index names
        val actualIndexNames = indexRequests.map { it.index() }
        expectedIndexNames.forEach { expectedIndexName ->
            assert(actualIndexNames.contains(expectedIndexName)) {
                "Expected index name $expectedIndexName not found in actual index names"
            }
        }

        // Verify that every actual index name can be found in the expected index names
        actualIndexNames.forEach { actualIndexName ->
            assert(expectedIndexNames.contains(actualIndexName)) {
                "Actual index name $actualIndexName not found in expected index names"
            }
        }

        // Every mapping must carry the entity_path_ keyword field.
        indexRequests.forEach { req ->
            val properties = req.mappings()?.properties() ?: emptyMap()
            assertTrue(properties.containsKey(ENTITY_PATH_FIELD_NAME), "Missing $ENTITY_PATH_FIELD_NAME in index: ${req.index()}")
            assertEquals(
                true,
                properties[ENTITY_PATH_FIELD_NAME]?.isKeyword,
                "Field $ENTITY_PATH_FIELD_NAME must be a keyword in index: ${req.index()}"
            )
        }

        // Compare serialized request bodies against golden JSON resources
        val missingGoldenFiles = mutableListOf<String>()
        indexRequests.forEach { req ->
            val index = req.index()
            val actual = JsonTestUtils.normalizeJson(JsonTestUtils.serializeRequestBodyToJson(req))
            val resourcePath = "elasticsearch/mappings/$index.json"
            val expected = this::class.java.classLoader.getResource(resourcePath)?.readText()
            if (expected == null) missingGoldenFiles.add(resourcePath) else {
                val expectedNorm = JsonTestUtils.normalizeJson(expected)
                assertEquals(expectedNorm, actual, "Mismatch in CreateIndexRequest body for index: $index")
            }
        }
        assertEquals(emptyList(), missingGoldenFiles, "Missing golden mapping JSON resources: $missingGoldenFiles")
    }

    @Test
    fun `index names mirror entity full names exactly once`() {
        val entityMetas = addressBookEntityMetas()
        val requests = createIndexRequests(addressBookMetaModel)
        val expectedNames = entityMetas.map { getIndexName(it) }

        assertEquals(entityMetas.size, requests.size)
        assertEquals(expectedNames.size, expectedNames.toSet().size, "Duplicate index names")
        assertEquals(expectedNames.toSet(), requests.map { it.index() }.toSet())
        expectedNames.forEach { name ->
            assertTrue('_' in name || name.isNotEmpty(), "Empty index name")
            assertTrue('/' !in name, "Index name must not contain slashes: $name")
            assertTrue("__" in name, "Index name must join package and entity: $name")
        }
        // `getIndexName` is the single definition of the naming scheme.
        entityMetas.forEach { meta ->
            val fullName = getFullName(meta) ?: error("Entity meta-model is not resolved")
            assertEquals(fullName.removePrefix("/").replace("/", "__"), getIndexName(meta))
        }
    }

    @Test
    fun `every mapping carries entity_path_ as a keyword`() {
        listOf(null, mappingDelegates(delegateRegistries())).forEach { delegates ->
            createIndexRequests(addressBookMetaModel, delegates).forEach { request ->
                val properties = request.mappings()?.properties() ?: emptyMap()
                assertTrue(
                    properties.containsKey(ENTITY_PATH_FIELD_NAME),
                    "Missing $ENTITY_PATH_FIELD_NAME in index: ${request.index()}"
                )
                assertEquals(
                    true,
                    properties[ENTITY_PATH_FIELD_NAME]?.isKeyword,
                    "Field $ENTITY_PATH_FIELD_NAME must be a keyword in index: ${request.index()}"
                )
            }
        }
    }
}