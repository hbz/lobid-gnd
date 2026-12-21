/* Copyright 2017-2018 Fabian Steeg, hbz. Licensed under the EPL 2.0 */

package modules;

import static controllers.HomeController.CONFIG;
import static controllers.HomeController.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.elasticsearch.action.admin.indices.validate.query.ValidateQueryAction;
import org.elasticsearch.action.admin.indices.validate.query.ValidateQueryRequestBuilder;
import org.elasticsearch.action.admin.indices.validate.query.ValidateQueryResponse;
import org.elasticsearch.action.search.SearchRequestBuilder;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.client.Client;
import org.elasticsearch.client.transport.TransportClient;
import org.elasticsearch.common.geo.GeoPoint;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.transport.InetSocketTransportAddress;
import org.elasticsearch.index.query.BoolQueryBuilder;
import org.elasticsearch.index.query.BoostingQueryBuilder;
import org.elasticsearch.index.query.MatchQueryBuilder;
import org.elasticsearch.index.query.Operator;
import org.elasticsearch.index.query.QueryBuilder;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.index.query.QueryStringQueryBuilder;
import org.elasticsearch.search.aggregations.AggregationBuilders;
import org.elasticsearch.search.sort.FieldSortBuilder;
import org.elasticsearch.search.sort.SortBuilders;
import org.elasticsearch.search.sort.SortOrder;
import org.elasticsearch.transport.client.PreBuiltTransportClient;

import controllers.HomeController;
import play.Logger;
import play.inject.ApplicationLifecycle;

public interface IndexComponent {

	/**
	 * The index fields holding geo coordinates that can be addressed by the
	 * {@code location} query parameter: the entity's own point (e.g. places)
	 * and the places of birth, death, and activity.
	 */
	static final List<String> GEO_FIELDS = Arrays.asList("geo", "placeOfBirth.geo", "placeOfDeath.geo",
			"placeOfActivity.geo");

	/**
	 * The distance in which a single point given via the {@code location} query
	 * parameter matches.
	 */
	static final String LOCATION_DISTANCE = "100m";

	Client client();

	SearchResponse query(String q, String filter, String sort, int from, int size);

	SearchResponse query(String q, String filter, String location, String sort, int from, int size);

	SearchResponse query(QueryBuilder q, String filter, QueryBuilder optional, String sort, int from, int size);

	QueryStringQueryBuilder queryStringQuery(String q);

	boolean validate(String s);

	/**
	 * Build a geo query for the given location: a single "lat,lon" point or
	 * geohash, or a polygon of space separated points. A single or double point
	 * is matched via a geo distance query, three or more points define a
	 * polygon. Any of the {@link #GEO_FIELDS} may match (OR).
	 */
	static QueryBuilder locationQuery(String location) {
		List<GeoPoint> points = new ArrayList<>();
		for (String point : location.trim().split("\\s+")) {
			points.add(new GeoPoint(point.trim()));
		}
		BoolQueryBuilder result = QueryBuilders.boolQuery();
		if (points.size() <= 2) {
			for (GeoPoint point : points) {
				for (String field : GEO_FIELDS) {
					result.should(QueryBuilders.geoDistanceQuery(field).point(point.getLat(), point.getLon())
							.distance(LOCATION_DISTANCE));
				}
			}
		} else {
			for (String field : GEO_FIELDS) {
				result.should(QueryBuilders.geoPolygonQuery(field, points));
			}
		}
		return result;
	}

	public default SearchResponse query(String q) {
		return query(q, "", "", "", 0, 10);
	}

}

@Singleton
class ElasticsearchServer implements IndexComponent {

	private static final Settings SETTINGS = Settings.builder()
			.put("cluster.name", HomeController.config("index.prod.cluster")).build();

	private final TransportClient client;

	@Inject
	public ElasticsearchServer(ApplicationLifecycle lifecycle) {
		client = new PreBuiltTransportClient(SETTINGS);
		CONFIG.getStringList("index.prod.hosts").forEach((host) -> {
			try {
				client.addTransportAddress(new InetSocketTransportAddress(InetAddress.getByName(host), 9300));
			} catch (UnknownHostException e) {
				e.printStackTrace();
			}
		});
		lifecycle.addStopHook(() -> {
			client.close();
			return null;
		});
	}

	@Override
	public Client client() {
		return client;
	}

	@Override
	public SearchResponse query(String q, String filter, String sort, int from, int size) {
		return runQuery(filter, "", null, sort, from, size, mainQuery(q));
	}

	@Override
	public SearchResponse query(String q, String filter, String location, String sort, int from, int size) {
		return runQuery(filter, location, null, sort, from, size, mainQuery(q));
	}

	@Override
	public SearchResponse query(QueryBuilder q, String filter, QueryBuilder optional, String sort, int from, int size) {
		return runQuery(filter, "", optional, sort, from, size, q);
	}

	private QueryBuilder mainQuery(String q) {
		return queryStringQuery(q).field("_all").field("preferredName.ngrams").field("variantName.ngrams")
				.field("preferredName", 2f).field("preferredName.ascii", 2f).field("variantName", 1f)
				.field("variantName.ascii", 1f).field("gndIdentifier", 2f);
	}

	private SearchResponse runQuery(String filter, String location, QueryBuilder optional, String sort, int from,
			int size, QueryBuilder positive) {
		MatchQueryBuilder negative = QueryBuilders.matchQuery("type", "UndifferentiatedPerson");
		BoostingQueryBuilder boostQuery = QueryBuilders.boostingQuery(positive, negative).negativeBoost(0.1f);
		BoolQueryBuilder query = QueryBuilders.boolQuery().must(boostQuery);
		if (!filter.isEmpty()) {
			query = query.filter(queryStringQuery(filter));
		}
		if (!location.isEmpty()) {
			query = query.filter(IndexComponent.locationQuery(location));
		}
		if (optional != null) {
			query = query.should(optional);
		}
		SearchRequestBuilder requestBuilder = client().prepareSearch(config("index.prod.name")).setQuery(query)
				.setFrom(from).setSize(size);
		if (!sort.isEmpty()) {
			String[] fieldAndOrder = sort.split(":");
			FieldSortBuilder fieldSort = SortBuilders.fieldSort(fieldAndOrder[0]);
			requestBuilder.addSort(
					fieldAndOrder.length == 2 ? fieldSort.order(SortOrder.fromString(fieldAndOrder[1])) : fieldSort);
		}
		for (String a : HomeController.AGGREGATIONS) {
			requestBuilder.addAggregation(AggregationBuilders.terms(a).field(a).size(1000));
		}
		Logger.debug("Search request: {}", requestBuilder);
		SearchResponse response = requestBuilder.get();
		return response;
	}

	@Override
	public QueryStringQueryBuilder queryStringQuery(String q) {
		// Clean up single forward slash, but keep regular /expressions/
		q = q.indexOf('/') == q.lastIndexOf('/') ? q.replace("/", " ") : q;
		return QueryBuilders.queryStringQuery(q).defaultOperator(Operator.AND);
	}

	@Override
	public boolean validate(String q) {
		final ValidateQueryResponse validationResponse = new ValidateQueryRequestBuilder(client,
				ValidateQueryAction.INSTANCE).setQuery(queryStringQuery(q)).setExplain(true).get();
		return validationResponse.isValid();
	}
}