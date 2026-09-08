package org.treeWare.elasticsearch.operator.delegate.geoPoint

import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.util.ObjectBuilder
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchMappingEntityDelegate

/** Maps a geo `point` composition stored inline to the native `geo_point` type. */
class GeoPointMappingEntityDelegate : ElasticsearchMappingEntityDelegate {
    override fun mapProperty(builder: Property.Builder): ObjectBuilder<Property> = builder.geoPoint { it }
}
