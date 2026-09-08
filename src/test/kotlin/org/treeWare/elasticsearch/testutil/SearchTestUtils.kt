package org.treeWare.elasticsearch.testutil

import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.json.JsonData
import com.fasterxml.jackson.databind.ObjectMapper

private val objectMapper = ObjectMapper()

/** Builds a search hit for the given index, id and `_source` map. */
internal fun searchHit(index: String, id: String, source: Map<String, Any?>): Hit<JsonData> =
    Hit.of { builder ->
        builder.index(index).id(id).source(JsonData.fromJson(objectMapper.writeValueAsString(source)))
        builder
    }
