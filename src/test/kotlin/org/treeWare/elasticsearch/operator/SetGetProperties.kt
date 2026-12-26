package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.treeWare.elasticsearch.testutil.InMemoryElasticsearchTransport
import org.treeWare.elasticsearch.testutil.delegateRegistries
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

class SetGetProperties {
    private val registries = delegateRegistries()
    private val setDelegates: EntityDelegateRegistry<SetEntityDelegate>? =
        registries.get(SetOperatorId)
    private val getDelegates: EntityDelegateRegistry<GetEntityDelegate>? =
        registries.get(GetOperatorId)

    @Test
    fun `random set-requests round-trip through set and get`() = runTest {
        checkAll(
            iterations = 20,
            hashedAddressBookTrees(),
            hashedAddressBookTrees()
        ) { old, new ->
            val transport = InMemoryElasticsearchTransport()
            val client = ElasticsearchClient(transport)

            // Seed the store with `old` as a CREATE, then bring it to `new`
            // via the difference of the two trees as a set-request.
            // Single-field entity `_id`s carry no key segments, so independently
            // random single keys round-trip as ordinary field values.
            // Drawn trees are read-only; copy before mutating with aux.
            val oldMutable = hashedAddressBookRootEntityFactory(null)
            copy(old, oldMutable)
            setSetAux(oldMutable, SetAux.CREATE)
            assertEquals(Response.Success, set(oldMutable, client, setEntityDelegates = setDelegates))

            val setRequest = difference(old, new, ::hashedAddressBookRootEntityFactory).toSetRequest()
            assertEquals(Response.Success, set(setRequest, client, setEntityDelegates = setDelegates))

            val responseModel = MutableEntityModel(hashedAddressBookRootEntityMeta, null)
            assertEquals(Response.Success, get("*:*", client, responseModel, getEntityDelegates = getDelegates))
            assertTrue(equals(new, responseModel), "Response differs from new")
        }
    }
}
