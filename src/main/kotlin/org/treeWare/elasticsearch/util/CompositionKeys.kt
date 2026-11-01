package org.treeWare.elasticsearch.util

import org.treeWare.model.core.SingleFieldModel
import org.treeWare.model.core.getFieldName
import org.treeWare.model.core.isCompositionKey

/**
 * Document field name for a flattened composition-key leaf: `<composition-key-field>__<leaf>`.
 * This is the single definition of the flattened-leaf naming scheme shared by index mappings,
 * set, and get. Fully qualifying leaf names prevents collisions with sibling field names,
 * mirroring the `tree-ware-kotlin-mysql` composition-key column scheme.
 */
fun getCompositionKeyLeafFieldName(compositionKeyFieldName: String, leafFieldName: String): String =
    "${compositionKeyFieldName}__${leafFieldName}"

/**
 * Document field name for a field model: flattened to `<composition-key-field>__<leaf>` when the field is a
 * composition-key leaf, else the plain field name. Safe to call for any field; a no-op for non-flattened fields.
 */
fun getFieldDocumentName(field: SingleFieldModel): String {
    val parentEntity = field.parent
    return if (parentEntity != null && isCompositionKey(parentEntity)) {
        val compositionKeyField = requireNotNull(parentEntity.parent) { "Composition-key entity does not have parent field" }
        getCompositionKeyLeafFieldName(getFieldName(compositionKeyField), getFieldName(field))
    } else getFieldName(field)
}


