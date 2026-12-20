package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import org.treeWare.elasticsearch.testutil.InMemoryElasticsearchTransport
import org.treeWare.elasticsearch.testutil.delegateRegistries
import org.treeWare.metaModel.addressBookRootEntityFactory
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.core.AssociationModel
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.core.PrimitiveModel
import org.treeWare.model.core.SetFieldModel
import org.treeWare.model.core.SingleFieldModel
import org.treeWare.model.decodeJsonStringIntoEntity
import org.treeWare.model.decoder.stateMachine.MultiAuxDecodingStateMachineFactory
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.GetEntityDelegate
import org.treeWare.model.operator.GetOperatorId
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate
import org.treeWare.model.operator.SetOperatorId
import org.treeWare.model.operator.difference
import org.treeWare.model.operator.equals
import org.treeWare.model.operator.set.aux.SET_AUX_NAME
import org.treeWare.model.operator.set.aux.SetAux
import org.treeWare.model.operator.set.aux.SetAuxStateMachine
import org.treeWare.model.operator.set.aux.setSetAux
import org.treeWare.model.operator.validateSet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CLARK_ID = "cc477201-48ec-4367-83a4-7fdbd92f8a6f"

private val auxDecodingFactory = MultiAuxDecodingStateMachineFactory(SET_AUX_NAME to { SetAuxStateMachine(it) })

/**
 * Focused set-request tests for `Difference#toSetRequest()` output (issue #2).
 *
 * Each test seeds the store with an `old` tree (as CREATE), converts
 * `difference(old, new)` into a set-request, applies it, and reads the tree
 * back with `get`, asserting the response equals `new` plus the
 * behavior-specific expectation:
 * - null single-field values remove the field (deletion markers),
 * - association updates replace the old path completely,
 * - single-composition keys update in place.
 */
class SetRequestTests {
    private val registries = delegateRegistries()
    private val setDelegates: EntityDelegateRegistry<SetEntityDelegate>? =
        registries.get(SetOperatorId)
    private val getDelegates: EntityDelegateRegistry<GetEntityDelegate>? =
        registries.get(GetOperatorId)

    @Test
    fun `nulled single field in update removes the field`() {
        val old = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": true,
            |      "hero_name": "Superman"
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        // Only `hero_name` is gone: it must be nulled (not dropped) in the
        // set-request, so the stored document loses the field.
        val new = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": true
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        val response = setRequestRoundTrip(old, new)
        assertTrue(equals(new, response), "Response differs from new")
        val clark = findPerson(response, CLARK_ID)
        assertNull(clark.getField("hero_name"), "Deleted hero_name survived the update")
        assertEquals("Kent", stringField(clark, "last_name"), "Unchanged field must be retained")
    }

    @Test
    fun `association update replaces the old path`() {
        val old = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": true,
            |      "group": {
            |        "groups": [
            |          {
            |            "name": "DC",
            |            "sub_groups": [
            |              {
            |                "name": "Superman"
            |              }
            |            ]
            |          }
            |        ]
            |      }
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        val new = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": true,
            |      "group": {
            |        "groups": [
            |          {
            |            "name": "Marvel",
            |            "sub_groups": [
            |              {
            |                "name": "Spider-Man"
            |              }
            |            ]
            |          }
            |        ]
            |      }
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        val response = setRequestRoundTrip(old, new)
        assertTrue(equals(new, response), "Response differs from new")
        val groups = associationTargets(findPerson(response, CLARK_ID), "group", "groups")
        assertEquals(1, groups.size, "Stale association path survived the update")
        assertEquals("Marvel", stringField(groups.single(), "name"))
        val subGroups = (groups.single().getField("sub_groups") as SetFieldModel).values
        assertEquals(1, subGroups.size, "Stale association sub-path survived the update")
        assertEquals("Spider-Man", stringField(subGroups.single() as EntityModel, "name"))
    }

    @Test
    fun `update overwrites keys of single composition entities`() {
        val old = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": false,
            |      "keyless": {
            |        "name": "k",
            |        "keyed_child": {
            |          "name": "old",
            |          "other": 1
            |        },
            |        "keyless_child": {
            |          "name": "c"
            |        }
            |      }
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        // Only the key changes; nothing else in the request is updated.
        val new = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": false,
            |      "keyless": {
            |        "name": "k",
            |        "keyed_child": {
            |          "name": "new",
            |          "other": 1
            |        },
            |        "keyless_child": {
            |          "name": "c"
            |        }
            |      }
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        val response = setRequestRoundTrip(old, new)
        assertTrue(equals(new, response), "Response differs from new")
        // The keyed child is matched by field name (its parent is a single
        // field), so its key is an ordinary value and is overwritten.
        val keyless = (findPerson(response, CLARK_ID).getField("keyless") as SingleFieldModel).value as EntityModel
        val keyedChild = (keyless.getField("keyed_child") as SingleFieldModel).value as EntityModel
        assertEquals("new", stringField(keyedChild, "name"), "Changed single-composition key was not applied")
    }

    @Test
    fun `explicit subtree delete retains shells`() {
        // The pre-0.5.5.0 explicit subtree-delete shape (every entity marked
        // `delete`, keys-only leaves) is still accepted by `validateSet`.
        // Keys-only entities are removed whole, but every entity that names
        // children is only field-deleted, so branch shells are retained
        // (mirroring `InMemorySetDelegate`, which never prunes).
        val seed = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": true,
            |      "keyless": {
            |        "name": "k",
            |        "keyed_child": {
            |          "name": "old",
            |          "other": 1
            |        },
            |        "keyless_child": {
            |          "name": "c"
            |        }
            |      }
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        val request = decodeRequest(
            """
            |{
            |  "set_": "delete",
            |  "persons": [
            |    {
            |      "set_": "delete",
            |      "id": "$CLARK_ID",
            |      "keyless": {
            |        "set_": "delete",
            |        "keyed_child": {
            |          "set_": "delete",
            |          "name": "old"
            |        },
            |        "keyless_child": {
            |          "set_": "delete"
            |        }
            |      }
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        assertTrue(validateSet(request).isEmpty(), "Explicit subtree delete must be valid")

        val transport = InMemoryElasticsearchTransport()
        val client = ElasticsearchClient(transport)
        setSetAux(seed, SetAux.CREATE)
        assertEquals(Response.Success, set(seed, client, setEntityDelegates = setDelegates))
        assertEquals(Response.Success, set(request, client, setEntityDelegates = setDelegates))

        val response = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(Response.Success, get("*:*", client, response, getEntityDelegates = getDelegates))
        val expected = decodeTree(
            """
            |{
            |  "name": "Super Heroes",
            |  "persons": [
            |    {
            |      "id": "$CLARK_ID",
            |      "first_name": "Clark",
            |      "last_name": "Kent",
            |      "is_hero": true,
            |      "keyless": {
            |        "name": "k"
            |      }
            |    }
            |  ]
            |}
            """.trimMargin()
        )
        assertTrue(equals(expected, response), "Response differs from expected")
        val keyless = (findPerson(response, CLARK_ID).getField("keyless") as SingleFieldModel).value as EntityModel
        assertNull(keyless.getField("keyed_child"), "Explicitly deleted keyed child survived")
        assertNull(keyless.getField("keyless_child"), "Explicitly deleted keyless child survived")
        assertEquals("k", stringField(keyless, "name"), "Keyless shell must be retained")
    }

    // Helpers

    private fun decodeTree(json: String): MutableEntityModel {
        val tree = addressBookRootEntityFactory(null)
        decodeJsonStringIntoEntity(json, entity = tree)
        return tree
    }

    private fun decodeRequest(json: String): MutableEntityModel {
        val tree = addressBookRootEntityFactory(null)
        decodeJsonStringIntoEntity(
            json,
            multiAuxDecodingStateMachineFactory = auxDecodingFactory,
            entity = tree
        )
        return tree
    }

    /**
     * Seeds the store with [old] as CREATE, applies
     * `difference(old, new).toSetRequest()`, and reads the tree back.
     */
    private fun setRequestRoundTrip(old: MutableEntityModel, new: MutableEntityModel): MutableEntityModel {
        val transport = InMemoryElasticsearchTransport()
        val client = ElasticsearchClient(transport)

        setSetAux(old, SetAux.CREATE)
        assertEquals(Response.Success, set(old, client, setEntityDelegates = setDelegates))

        val setRequest = difference(old, new, ::addressBookRootEntityFactory).toSetRequest()
        assertEquals(Response.Success, set(setRequest, client, setEntityDelegates = setDelegates))

        val response = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(Response.Success, get("*:*", client, response, getEntityDelegates = getDelegates))
        return response
    }

    private fun findPerson(response: MutableEntityModel, id: String): EntityModel {
        val persons = response.getField("persons") as? SetFieldModel
            ?: throw AssertionError("Response has no persons field")
        return persons.values.map { it as EntityModel }.single { stringField(it, "id") == id }
    }

    private fun stringField(entity: EntityModel, fieldName: String): String? =
        ((entity.getField(fieldName) as? SingleFieldModel)?.value as? PrimitiveModel)?.value as? String

    /** Association target entities under the given root field (e.g. `groups` under `group`). */
    private fun associationTargets(entity: EntityModel, associationName: String, rootFieldName: String): List<EntityModel> {
        val association = (entity.getField(associationName) as? SingleFieldModel)?.value as? AssociationModel
            ?: throw AssertionError("Entity has no association $associationName")
        val target = association.value
        val rootField = target.getField(rootFieldName) as? SetFieldModel
            ?: throw AssertionError("Association $associationName target has no $rootFieldName")
        return rootField.values.map { it as EntityModel }
    }
}
