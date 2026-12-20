package org.treeWare.elasticsearch.operator

import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.elasticsearch.document.DroppedSet
import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchSetDelegate
import org.treeWare.model.core.*
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate

/**
 * Document requests generated from a set-model: per-entity-instance bulk
 * [operations] plus [droppedSets] (dropped compositions with no member
 * identity, removed via delete-by-query instead of `_bulk`).
 */
data class DocumentRequests(
    val operations: List<DocumentOperation>,
    val droppedSets: List<DroppedSet>
)

/**
 * Creates per-entity-instance document operations from a set-model, one per
 * entity. Deletes come before creates and updates; creates and updates are
 * in traversal order. This is the Elasticsearch analog of MySQL DML
 * generation: pure request generation with no client interaction.
 *
 * - `CREATE` entities produce [org.treeWare.elasticsearch.document.DocumentOperation.Create] with a source map
 * containing [ENTITY_PATH_FIELD_NAME], key fields (composition-key leaves stored under fully-qualified
 * `<composition-key-field>__<leaf>` names so they cannot collide with sibling fields) and all other
 * single-valued fields of the entity. Composition fields are skipped: each entity instance
 * is stored as its own document in its entity's dedicated index.
 * - `UPDATE` entities produce [org.treeWare.elasticsearch.document.DocumentOperation.Update] with a partial source
 * map containing only the fields being updated, so the existing document is
 * merged rather than replaced.
 * - Keys-only (or empty) `DELETE` entities produce
 * [org.treeWare.elasticsearch.document.DocumentOperation.Delete]. Any other
 * `DELETE` entity produces an `Update` nulling its null-marked fields (and a
 * missing document is tolerated), retaining the shell; `DELETE`-marked
 * composition children produce their own operations.
 * - Dropped compositions (null-marked sets) produce [DroppedSet] entries
 * (delete-by-query targets), not bulk operations.
 * - Fields with null values are omitted from the source map.
 *
 * @param model The set-model (with `set` aux values) to be stored in Elasticsearch.
 * @param setEntityDelegates Single-value entity delegates (e.g. geo-point);
 * compositions with a registered delegate are encoded inline, others must not
 * appear (each entity instance is stored as its own document).
 * @return The document operations with deletes before creates and updates
 * (creates and updates are in model-traversal order) plus the dropped sets.
 * @throws IllegalStateException if the set traversal reports errors.
 */
fun createDocumentRequests(
    model: EntityModel,
    setEntityDelegates: EntityDelegateRegistry<SetEntityDelegate>? = null
): DocumentRequests {
    val setDelegate = ElasticsearchSetDelegate(setEntityDelegates)
    when (val response = org.treeWare.model.operator.set(model, setDelegate, setEntityDelegates)) {
        Response.Success -> Unit
        is Response.ErrorList -> throw IllegalStateException(
            "Unable to generate document requests: " +
                response.errorList.joinToString("; ") { it.toString() }
        )
        is Response.ErrorModel -> throw IllegalStateException("Unable to generate document requests")
        is Response.Model -> throw IllegalStateException("Unable to generate document requests")
    }
    return DocumentRequests(setDelegate.operations, setDelegate.droppedSets)
}
