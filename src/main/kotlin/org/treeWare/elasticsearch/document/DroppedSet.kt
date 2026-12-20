package org.treeWare.elasticsearch.document

/**
 * Deletes all documents holding the members of a dropped composition set
 * (issued as an Elasticsearch delete-by-query request, not as `_bulk`
 * operations, since dropped sets carry no member identity to address
 * documents by `_id`).
 *
 * [indices] are the indices holding the set's member documents (including
 * indices of nested compositions); [pathPrefix] is the entity path of the
 * dropped set (`/<ancestor-keys>/<set-field>`), matched as a prefix against
 * the stored `entity_path_` field.
 */
data class DroppedSet(
    val indices: List<String>,
    val pathPrefix: String
)
