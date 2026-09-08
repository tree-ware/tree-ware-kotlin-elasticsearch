package org.treeWare.elasticsearch.operator.delegate

import org.treeWare.model.core.EntityModel
import org.treeWare.model.operator.SetEntityDelegate

/**
 * Set-side hook for entities stored as a single document value (instead of
 * their own document), mirroring MySQL `MySqlSetEntityDelegate`.
 *
 * A composition field whose target entity has a registered single-value
 * delegate is encoded inline under the composition field name (the core set
 * traversal reports such fields in `other` and never visits the composed
 * entity, so no separate document is generated for it).
 */
interface ElasticsearchSetEntityDelegate : SetEntityDelegate {
    /**
     * Encodes the composition [entity] as a single JSON-compatible document
     * value stored under the composition field name. Null omits the field
     * from the document.
     */
    fun encodeSingleValue(entity: EntityModel): Any?
}
