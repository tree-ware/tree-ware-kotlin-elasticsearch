package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.treeWare.elasticsearch.testutil.InMemoryElasticsearchTransport
import org.treeWare.elasticsearch.testutil.assertFullRoundTrip
import org.treeWare.elasticsearch.testutil.delegateRegistries
import org.treeWare.elasticsearch.testutil.personEntities
import org.treeWare.elasticsearch.testutil.seeds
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

class SetGetProperties {
    private val registries = delegateRegistries()
    private val setDelegates: EntityDelegateRegistry<SetEntityDelegate>? =
        registries.get(SetOperatorId)
    private val getDelegates: EntityDelegateRegistry<GetEntityDelegate>? =
        registries.get(GetOperatorId)

    @Test
    fun `created trees round-trip through set and get`() = runTest {
        checkAll(iterations = 20, addressBookTrees(), seeds()) { tree, _ ->
            val transport = InMemoryElasticsearchTransport()
            val client = ElasticsearchClient(transport)

            setSetAux(tree, SetAux.CREATE)
            assertEquals(Response.Success, set(tree, client, setEntityDelegates = setDelegates))

            val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
            assertEquals(Response.Success, get("*:*", client, responseModel, getEntityDelegates = getDelegates))
            assertFullRoundTrip(tree, responseModel)
        }
    }

    @Test
    fun `updates merge and deletes remove through set and get`() = runTest {
        checkAll(iterations = 20, addressBookTrees(), seeds()) { tree, seed ->
            val transport = InMemoryElasticsearchTransport()
            val client = ElasticsearchClient(transport)

            setSetAux(tree, SetAux.CREATE)
            assertEquals(Response.Success, set(tree, client, setEntityDelegates = setDelegates))

            // Update pass: rename the root and the first person, delete the last
            // person when there is more than one (deleting under an UPDATE is valid).
            val persons = personEntities(tree)
            setStringSingleField(tree, "name", "Updated$seed")
            val updated = persons.firstOrNull()
            if (updated != null) setStringSingleField(updated, "first_name", "Updated$seed")
            val deleted = persons.lastOrNull()?.takeIf { persons.size > 1 }
            if (deleted != null) setSetAux(deleted, SetAux.DELETE)
            setSetAux(tree, SetAux.UPDATE)
            assertEquals(Response.Success, set(tree, client, setEntityDelegates = setDelegates))

            val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
            assertEquals(Response.Success, get("*:*", client, responseModel, getEntityDelegates = getDelegates))
            if (deleted != null) {
                val personsField = tree.getField("persons") as? MutableSetFieldModel
                assertTrue(personsField?.removeValue(deleted) == true, "Deleted person is missing from the tree")
            }
            assertFullRoundTrip(tree, responseModel)
        }
    }

}
