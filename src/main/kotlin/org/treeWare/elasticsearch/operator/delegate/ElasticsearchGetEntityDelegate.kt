package org.treeWare.elasticsearch.operator.delegate

import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.operator.GetEntityDelegate

/**
 * Get-side hook for entities stored as a single document value (instead of
 * their own document), mirroring MySQL `MySqlGetEntityDelegate`.
 */
interface ElasticsearchGetEntityDelegate : GetEntityDelegate {
    /**
     * Decodes a stored single document [value] into the composition entity
     * under [fieldName] of [responseParentEntity] (creating it as needed).
     * A null [value] leaves the field unset.
     *
     * @return Decode errors (empty when decoding succeeds).
     */
    fun decodeSingleValue(
        responseParentEntity: MutableEntityModel,
        fieldName: String,
        value: Any?
    ): List<String>
}
