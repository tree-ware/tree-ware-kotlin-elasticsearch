package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.treeWare.elasticsearch.test.ElasticsearchTestContainer
import org.treeWare.elasticsearch.testutil.assertFullRoundTrip
import org.treeWare.elasticsearch.testutil.delegateRegistries
import org.treeWare.elasticsearch.testutil.deleteIndices
import org.treeWare.elasticsearch.testutil.personEntities
import org.treeWare.elasticsearch.testutil.seeds
import org.treeWare.metaModel.addressBookMetaModel
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.core.MutableSetFieldModel
import org.treeWare.model.core.setStringSingleField
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.GetEntityDelegate
import org.treeWare.model.operator.GetOperatorId
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate
import org.treeWare.model.operator.SetOperatorId
import org.treeWare.model.operator.set.aux.SetAux
import org.treeWare.model.operator.set.aux.setSetAux
import org.treeWare.model.random.addressBookTrees
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Live round-trip property against testcontainers Elasticsearch, driving both
 * operators under test: random trees are written with `set` and read back with
 * `get`, and entire trees are compared with the `difference` operator.
 *
 * Each iteration starts from fresh indices, marks a random tree CREATE, writes
 * it with the `set` operator, refreshes, and reads it back with a match-all
 * `get`. A second pass marks the tree UPDATE (with a new root name and first
 * name, deleting the last person when there is more than one) and asserts the
 * merged result. Iterations stay small (3): the container starts once per JVM
 * and each iteration pays index setup plus two set/refresh/get cycles.
 *
 * This covers what the in-memory fake cannot: query evaluation, refresh
 * visibility, mapping application and real bulk/update/delete semantics.
 */
@Tag("integrationTest")
class SetGetIntegrationProperties {
    private val registries = delegateRegistries()
    private val setDelegates: EntityDelegateRegistry<SetEntityDelegate>? =
        registries.get(SetOperatorId)
    private val getDelegates: EntityDelegateRegistry<GetEntityDelegate>? =
        registries.get(GetOperatorId)

    @Test
    fun `random trees round-trip through set and get`() = runTest {
        val client = ElasticsearchTestContainer.newClient()
        val indexNames = createIndexRequests(addressBookMetaModel).map { it.index() }
        try {
            checkAll(iterations = 3, addressBookTrees(), seeds()) { tree, seed ->
                deleteIndices(client, indexNames)
                createIndices(
                    client,
                    addressBookMetaModel,
                    mappingEntityDelegates = registries.get(CreateIndexRequestsOperatorId)
                )

                setSetAux(tree, SetAux.CREATE)
                assertEquals(Response.Success, set(tree, client, setEntityDelegates = setDelegates))
                client.indices().refresh { it.index(indexNames) }
                assertFullRoundTrip(tree, getAll(client))

                val persons = personEntities(tree)
                setStringSingleField(tree, "name", "Updated$seed")
                val updated = persons.firstOrNull()
                if (updated != null) setStringSingleField(updated, "first_name", "Updated$seed")
                val deleted = persons.lastOrNull()?.takeIf { persons.size > 1 }
                if (deleted != null) setSetAux(deleted, SetAux.DELETE)
                setSetAux(tree, SetAux.UPDATE)
                assertEquals(Response.Success, set(tree, client, setEntityDelegates = setDelegates))
                client.indices().refresh { it.index(indexNames) }

                if (deleted != null) {
                    val personsField = tree.getField("persons") as? MutableSetFieldModel
                    assertTrue(personsField?.removeValue(deleted) == true, "Deleted person is missing from the tree")
                }
                assertFullRoundTrip(tree, getAll(client))
            }
        } finally {
            deleteIndices(client, indexNames)
        }
    }

    private fun getAll(client: ElasticsearchClient): MutableEntityModel {
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(Response.Success, get("*:*", client, responseModel, getEntityDelegates = getDelegates))
        return responseModel
    }
}
