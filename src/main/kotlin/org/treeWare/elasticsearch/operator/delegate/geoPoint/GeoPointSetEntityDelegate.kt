package org.treeWare.elasticsearch.operator.delegate.geoPoint

import org.treeWare.elasticsearch.operator.delegate.ElasticsearchSetEntityDelegate
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.getSingleDouble

/**
 * Encodes a geo `point` composition (`latitude`, `longitude`) as an
 * Elasticsearch `geo_point` object value (`{"lat": ..., "lon": ...}`).
 */
class GeoPointSetEntityDelegate : ElasticsearchSetEntityDelegate {
    override fun isSingleValue(): Boolean = true

    override fun encodeSingleValue(entity: EntityModel): Any? {
        val latitude = getSingleDouble(entity, "latitude")
        val longitude = getSingleDouble(entity, "longitude")
        // A point without coordinates stores nothing (the analog of MySQL
        // storing NULL for it); the caller omits nulls from the document.
        if (latitude == null || longitude == null) return null
        return mapOf("lat" to latitude, "lon" to longitude)
    }
}
