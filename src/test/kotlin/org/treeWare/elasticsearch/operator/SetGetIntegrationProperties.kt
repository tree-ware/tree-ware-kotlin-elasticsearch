package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.treeWare.elasticsearch.test.ElasticsearchTestContainer
import org.treeWare.elasticsearch.testutil.delegateRegistries
import org.treeWare.elasticsearch.testutil.deleteIndices
import org.treeWare.metaModel.addressBookMetaModel
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.GetEntityDelegate
import org.treeWare.model.operator.GetOperatorId
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate
import org.treeWare.model.operator.SetOperatorId
import org.treeWare.model.operator.copy
import org.treeWare.model.operator.difference
import org.treeWare.model.operator.equals
import org.treeWare.model.operator.set.aux.SetAux
import org.treeWare.model.operator.set.aux.setSetAux
import org.treeWare.model.random.hashedAddressBookRootEntityFactory
import org.treeWare.model.random.hashedAddressBookRootEntityMeta
import org.treeWare.model.random.hashedAddressBookTrees
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Live round-trip property against testcontainers Elasticsearch, driving both
 * operators under test: two random trees (`old` and `new`) share a meta-model
 * with hashed and encrypted passwords, their difference becomes a set-request,
 * and entire trees are compared with the `equals` operator.
 *
 * Each iteration starts from fresh indices, marks `old` CREATE and writes it
 * with the `set` operator, converts `difference(old, new)` into a set-request
 * and applies it, refreshes, and reads back with a match-all `get`, asserting
 * the response equals `new`. Iterations stay small (3): the container starts
 * once per JVM and each iteration pays index setup plus two set/refresh/get
 * cycles.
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
    fun `random set-requests round-trip through set and get`() = runTest {
        val client = ElasticsearchTestContainer.newClient()
        val indexNames = createIndexRequests(addressBookMetaModel).map { it.index() }
        try {
            checkAll(
                iterations = 3,
                hashedAddressBookTrees(),
                hashedAddressBookTrees()
            ) { old, new ->
                deleteIndices(client, indexNames)
                createIndices(
                    client,
                    addressBookMetaModel,
                    mappingEntityDelegates = registries.get(CreateIndexRequestsOperatorId)
                )

                // Single-field entity `_id`s carry no key segments, so
                // independently random single keys round-trip as ordinary
                // field values.
                // Drawn trees are read-only; copy before mutating with aux.
                val oldMutable = hashedAddressBookRootEntityFactory(null)
                copy(old, oldMutable)
                setSetAux(oldMutable, SetAux.CREATE)
                assertEquals(Response.Success, set(oldMutable, client, setEntityDelegates = setDelegates))

                val setRequest = difference(old, new, ::hashedAddressBookRootEntityFactory).toSetRequest()
                assertEquals(Response.Success, set(setRequest, client, setEntityDelegates = setDelegates))
                client.indices().refresh { it.index(indexNames) }

                assertTrue(equals(new, getAll(client)), "Response differs from new")
            }
        } finally {
            deleteIndices(client, indexNames)
        }
    }

    private fun getAll(client: ElasticsearchClient): MutableEntityModel {
        val responseModel = MutableEntityModel(hashedAddressBookRootEntityMeta, null)
        assertEquals(Response.Success, get("*:*", client, responseModel, getEntityDelegates = getDelegates))
        return responseModel
    }
}
