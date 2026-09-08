package org.treeWare.elasticsearch.operator.delegate

import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.util.ObjectBuilder

/**
 * Mapping-side hook for entities stored as a single document value (instead
 * of their own document), mirroring MySQL `GenerateDdlCommandsEntityDelegate`.
 *
 * A composition field whose target entity has a registered mapping delegate is
 * mapped inline (rather than skipped like other compositions, which are stored
 * as their own documents in dedicated indices).
 */
interface ElasticsearchMappingEntityDelegate {
    /** Maps the inline composition field to its index property. */
    fun mapProperty(builder: Property.Builder): ObjectBuilder<Property>
}
