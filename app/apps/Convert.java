/* Copyright 2017-2026 Fabian Steeg, hbz. Licensed under the EPL 2.0 */

package apps;

import static models.AuthorityResource.ELEMENTSET;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.GZIPInputStream;

import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.elasticsearch.action.get.GetResponse;
import org.elasticsearch.client.transport.TransportClient;
import org.elasticsearch.common.geo.GeoPoint;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.transport.InetSocketTransportAddress;
import org.elasticsearch.transport.client.PreBuiltTransportClient;
import org.metafacture.framework.MetafactureException;
import org.metafacture.framework.ObjectReceiver;
import org.metafacture.framework.helpers.DefaultStreamPipe;
import org.xml.sax.InputSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.jsonldjava.core.JsonLdOptions;
import com.vividsolutions.jts.geom.Coordinate;
import com.vividsolutions.jts.io.ParseException;
import com.vividsolutions.jts.io.WKTReader;
import com.github.jsonldjava.core.JsonLdProcessor;
import com.github.jsonldjava.utils.JsonUtils;
import com.google.common.collect.ImmutableMap;
import com.typesafe.config.Config;

import controllers.HomeController;
import models.AuthorityResource;
import models.GndOntology;
import play.Logger;
import play.libs.Json;

public class Convert {

	static final Config CONFIG = HomeController.CONFIG;

	static final TransportClient CLIENT = new PreBuiltTransportClient(
			Settings.builder().put("cluster.name", HomeController.config("index.boot.cluster")).build());

	static {
		CONFIG.getStringList("index.boot.hosts").forEach((host) -> {
			try {
				CLIENT.addTransportAddress(new InetSocketTransportAddress(InetAddress.getByName(host), 9300));
			} catch (UnknownHostException e) {
				e.printStackTrace();
			}
		});
	}

	static String config(String id) {
		return CONFIG.getString(id);
	}

	static final Map<String, Object> context = load();

	@SuppressWarnings("unchecked")
	static final Set<String> CONTEXT_PREDICATES = ((Map<String, Object>) context.get("@context")).values().stream()
			.map(v -> v instanceof Map ? ((Map<String, String>) v).get("@id") : (String) v)
			.filter(Objects::nonNull)
			.collect(Collectors.toUnmodifiableSet());

	static final Map<String, String> TYPES = CONFIG.getObject("types").entrySet().stream()
			.collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> e.getValue().unwrapped().toString()));

	@SuppressWarnings("unchecked")
	static final Map<String, List<String>> COLLECTIONS = CONFIG.getObject("collections").unwrapped().entrySet().stream()
			.collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> (List<String>) e.getValue()));

	static final Set<String> NWBIO = loadNwbio();

	static final String ENTITYFACTS_INDEX = config("index.entityfacts.index");
	static final String ENTITYFACTS_TYPE = config("index.entityfacts.type");
	static final String CONTEXT_DEV = config("context.dev");
	static final String CONTEXT_PROD = config("context.prod");
	static final String SUPERCLASS = config("data.superclass");

	static final Map<String, String> FRAME = ImmutableMap.of("@type", SUPERCLASS, "@embed", "@always");

	static final String ACADEMIC_DEGREE = ELEMENTSET + "gnd#academicDegree";
	static final String DATE_OF_BIRTH = ELEMENTSET + "gnd#dateOfBirth";
	static final String DATE_OF_DEATH = ELEMENTSET + "gnd#dateOfDeath";
	static final String SAME_AS_OWL = "http://www.w3.org/2002/07/owl#sameAs";
	static final String SAME_AS_SCHEMA = "http://schema.org/sameAs";
	static final String PREFERRED_NAME = ELEMENTSET + "gnd#preferredNameFor";
	static final String VARIANT_NAME = ELEMENTSET + "gnd#variantNameFor";
	static final String RDF_SYNTAX = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
	static final String TYPE = RDF_SYNTAX + "type";
	static final String LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
	static final String GND = ELEMENTSET + "gnd#";
	static final String COLLECTION = ELEMENTSET + "dnb#isDescribedIn";
	static final String DEPRECATED_URI = ELEMENTSET + "dnb#deprecatedUri";
	static final String DESCRIBED_BY = "http://www.w3.org/2007/05/powder-s#describedby";
	static final List<String> GEO_FIELDS = Arrays.asList("placeOfBirth", "placeOfDeath", "placeOfActivity");

	private static Set<String> loadNwbio() {
		try (Stream<String> lines = Files.lines(Paths.get("conf/nwbio.txt"))) {
			return lines.collect(Collectors.toSet());
		} catch (IOException e) {
			e.printStackTrace();
			return Collections.emptySet();
		}
	}

	static Map<String, GeoPoint> loadGeoLookup() {
		return loadGeoLookup(config("data.geo.file"));
	}

	/**
	 * Load a lookup map of GND place IDs to their geo coordinates from a
	 * (gzipped) JSON lines file downloaded via
	 * {@code curl "https://lobid.org/gnd/search?q=geo:*&format=jsonl"}.
	 * A missing file results in an empty map, so enrichment is simply skipped.
	 */
	public static Map<String, GeoPoint> loadGeoLookup(String file) {
		Map<String, GeoPoint> map = new HashMap<>(80_000);
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(
				new GZIPInputStream(Files.newInputStream(Paths.get(file))), StandardCharsets.UTF_8))) {
			reader.lines().filter(line -> !line.isEmpty()).map(line -> Json.parse(line))
					.filter(node -> node.hasNonNull("id") && node.get("geo") != null)
					.forEach(node -> map.put(node.get("id").asText(),
							new GeoPoint(
									node.get("geo").get("lat").asDouble(),
									node.get("geo").get("lon").asDouble())));
		} catch (IOException e) {
			Logger.warn("Could not load geo lookup from {}: {}", file, e.getMessage());
		}
		return Collections.unmodifiableMap(map);
	}

	static class ToAuthorityJson extends DefaultStreamPipe<ObjectReceiver<String>> {

		private final XPath xPath = XPathFactory.newInstance().newXPath();
		final Set<String> deprecated;
		final Map<String, GeoPoint> geo;

		ToAuthorityJson() {
			this(new CopyOnWriteArraySet<>());
		}

		ToAuthorityJson(Set<String> deprecated) {
			this(deprecated, Collections.emptyMap());
		}

		ToAuthorityJson(Set<String> deprecated, Map<String, GeoPoint> geo) {
			this.deprecated = deprecated;
			this.geo = geo;
		}

		@Override
		public void literal(String name, String value) {
			String id = null;
			try {
				id = xPath.evaluate(
						"/*[local-name() = 'RDF']/*[local-name() = 'Description']/*[local-name() = 'gndIdentifier']",
						new InputSource(new BufferedReader(new StringReader(value))));
			} catch (XPathExpressionException e) {
				throw new MetafactureException(String.format("XPath evaluation failed for '%s'", name), e);
			}
			Model model = sourceModel(value);
			if(NWBIO.contains(id) && value.contains("DifferentiatedPerson")) {
				model.add(model.createStatement(model.createResource("https://d-nb.info/gnd/" + id),
					model.createProperty("http://www.w3.org/2002/07/owl#sameAs"),
					model.createResource("https://biographie.nrw/" + id)));
			}
			String jsonLd = Convert.toJsonLd(id, model, false, deprecated, geo);
			if (jsonLd != null) {
				getReceiver().process(jsonLd);
			}
		}

		private static Model sourceModel(String rdf) {
			Model sourceModel = ModelFactory.createDefaultModel();
			sourceModel.read(new BufferedReader(new StringReader(rdf)), null, "RDF/XML");
			return sourceModel;
		}

	}

	public static String toJsonLd(String id, Model sourceModel, boolean dev, Set<String> deprecated) {
		return toJsonLd(id, sourceModel, dev, deprecated, Collections.emptyMap());
	}

	public static String toJsonLd(String id, Model sourceModel, boolean dev, Set<String> deprecated,
			Map<String, GeoPoint> geo) {
		String contextUrl = dev ? CONTEXT_DEV : CONTEXT_PROD;
		JsonLdOptions options = new JsonLdOptions();
		options.setCompactArrays(true);
		options.setProcessingMode("json-ld-1.1");
		try {
			Model model = preprocess(sourceModel, id, deprecated);
			StringWriter out = new StringWriter();
			RDFDataMgr.write(out, model, Lang.JSONLD);
			Object jsonLd = JsonUtils.fromString(out.toString());
			jsonLd = JsonLdProcessor.frame(jsonLd, new HashMap<>(FRAME), options);
			jsonLd = JsonLdProcessor.compact(jsonLd, context, options);
			return postprocess(id, contextUrl, jsonLd, geo);
		} catch (Exception e) {
			e.printStackTrace();
			return null;
		}
	}

	private static Model preprocess(Model model, String id, Set<String> deprecated) {
		Set<Statement> toRemove = new HashSet<>();
		Set<Statement> toAdd = new HashSet<>();
		model.listStatements().forEachRemaining(statement -> {
			String s = statement.getSubject().toString();
			String p = statement.getPredicate().toString();
			RDFNode o = statement.getObject();
			if (p.equals(DEPRECATED_URI) && !s.equals(o.toString())) {
				deprecated.add(o.toString().substring(AuthorityResource.GND_PREFIX.length()));
			}
			if (o.isURIResource()) {
				if (s.equals(o.toString())) { // remove self-ref statements
					toRemove.add(statement);
				} else {
					if (p.equals(SAME_AS_OWL)) {
						// Add `collection` details for `sameAs`
						// See https://github.com/hbz/lobid-gnd/issues/69
						Statement collectionStatement = model.createStatement(model.createResource(o.toString()),
								model.createProperty(COLLECTION), model.createResource(collectionId(o.toString())));
						toAdd.add(collectionStatement);
						toAdd.addAll(collectionDetails(o.toString(), model));
						// owl->schema:sameAs,https://github.com/hbz/lobid-gnd/issues/185
						toRemove.add(statement);
						toAdd.add(model.createStatement(statement.getSubject(), model.createProperty(SAME_AS_SCHEMA), o));
					} else if (!p.equals(DESCRIBED_BY)) {
						// Add `label` statement for any link
						// See https://github.com/hbz/lobid-gnd/issues/85
						// See https://github.com/hbz/lobid-gnd/issues/24
						Statement labelStatement = model//
								.createLiteralStatement(//
										model.createResource(o.toString()), //
										model.createProperty(LABEL), //
										GndOntology.label(o.toString()));
						toAdd.add(labelStatement);
					}
				}
			}
			if (p.equals(ACADEMIC_DEGREE) && o.isURIResource()) {
				// See https://github.com/hbz/lobid-gnd/commit/2cb4b9b
				replaceObjectLiteral(model, statement, o.toString(), toRemove, toAdd);
			} else if ((p.equals(DATE_OF_BIRTH) || p.equals(DATE_OF_DEATH)) //
					&& o.isLiteral() && o.asLiteral().getDatatypeURI() != null) {
				// See https://github.com/hbz/lobid-gnd/commit/2cb4b9b
				replaceObjectLiteral(model, statement, o.asLiteral().getString(), toRemove, toAdd);
			} else if ((p.equals(SAME_AS_OWL)) //
					&& o.isLiteral() && o.asLiteral().getDatatypeURI() != null) {
				// See https://github.com/hbz/lobid-gnd/commit/00ca2a6
				toRemove.add(statement);
				// owl->schema:sameAs,https://github.com/hbz/lobid-gnd/issues/185
				toAdd.add(model.createStatement(statement.getSubject(), model.createProperty(SAME_AS_SCHEMA),
						model.createResource(o.asLiteral().getString())));
			} else if (p.startsWith(PREFERRED_NAME) || p.startsWith(VARIANT_NAME)) {
				// See https://github.com/hbz/lobid-gnd/issues/3
				toRemove.add(statement);
				String general = p.startsWith(PREFERRED_NAME) ? GND + "preferredName" : GND + "variantName";
				RDFNode object = o.asLiteral().getLanguage().isEmpty() ? o
						: model.createLiteral(o.asLiteral().getValue().toString());
				toAdd.add(model.createStatement(statement.getSubject(), model.createProperty(general), object));
			} else if (p.equals(TYPE) && o.toString().startsWith(GND)) {
				// https://github.com/hbz/lobid-gnd/issues/1#issuecomment-312597639
				if (s.equals(AuthorityResource.GND_PREFIX + id)) {
					toAdd.add(model.createStatement(statement.getSubject(), statement.getPredicate(),
							model.createResource(SUPERCLASS)));
				}
				// See https://github.com/hbz/lobid-gnd/issues/2
				String newType = secondLevelTypeFor(o.toString());
				if (newType != null) {
					toAdd.add(model.createStatement(statement.getSubject(), statement.getPredicate(),
							model.createResource(newType)));
				}
			} else if (!toRemove.contains(statement) && !p.startsWith(RDF_SYNTAX) && !CONTEXT_PREDICATES.contains(p)) {
					Logger.debug("Skipping statement, predicate not found in context: {}", statement);
					toRemove.add(statement);
			}
		});
		toRemove.stream().forEach(e -> model.remove(e));
		toAdd.stream().forEach(e -> model.add(e));
		return model;
	}

	private static List<Statement> collectionDetails(String resourceId, Model model) {
		List<String> details = findCollection(resourceId);
		if (details == null) {
			Logger.warn("No collection details found for {}", resourceId);
			return Collections.emptyList();
		}
		List<String> properties = COLLECTIONS.get("properties");
		return IntStream.range(0, properties.size())
				.mapToObj(i -> model.createStatement(//
						model.createResource(details.get(0)), //
						model.createProperty(properties.get(i)), //
						model.createLiteral(details.get(i + 1))))
				.collect(Collectors.toList());
	}

	private static List<String> findCollection(String id) {
		String host = hostOf(id);
		return host == null ? null : COLLECTIONS.get(host);
	}

	private static String hostOf(String uri) {
		int start = uri.indexOf("://") + 3;
		if (start < 3)
			return null;
		int end = uri.indexOf('/', start);
		return end < 0 ? uri.substring(start) : uri.substring(start, end);
	}

	private static String secondLevelTypeFor(String type) {
		String parent = TYPES.get(type.substring(GND.length()));
		return parent == null ? null : GND + parent;
	}

	private static void replaceObjectLiteral(Model model, Statement statement, String newObjectLiteral,
			Set<Statement> toRemove, Set<Statement> toAdd) {
		toRemove.add(statement);
		toAdd.add(model.createStatement(statement.getSubject(), statement.getPredicate(),
				model.createLiteral(newObjectLiteral)));
	}

	private static Map<String, Object> load() {
		try {
			JsonNode node = Json
					.parse(Files.lines(Paths.get(config("context.file"))).collect(Collectors.joining("\n")));
			@SuppressWarnings("unchecked")
			Map<String, Object> map = Json.fromJson(node, Map.class);
			return map;
		} catch (IOException e) {
			e.printStackTrace();
			return null;
		}
	}

	private static String postprocess(String id, String contextUrl, Object jsonLd, Map<String, GeoPoint> geo) {
		JsonNode in = Json.toJson(jsonLd);
		JsonNode graph = in.get("@graph");
		JsonNode first = graph == null ? in : graph.elements().next();
		JsonNode result = in;
		if (first.isObject()) {
			@SuppressWarnings("unchecked") /* first.isObject() */
			Map<String, Object> res = Json.fromJson(first, TreeMap.class);
			res.put("@context", contextUrl);
			if (in.has("professionOrOccupation")) {
				res.put("professionOrOccupation", stream(in.get("professionOrOccupation"))
						.flatMap(node -> stream(node).filter(JsonNode::isObject)).collect(Collectors.toList()));
			}
			if (res.get("hasGeometry") instanceof List) {
				@SuppressWarnings("unchecked")
				List<Map<String, Object>> geometries = (List<Map<String, Object>>) res.get("hasGeometry");
				geometries.forEach(geometry -> addAsGeo(geometry, res));
			}
			GEO_FIELDS.forEach(field -> enrichPlaceGeo(res, field, geo));
			result = Json.toJson(res);
		}
		return Json.stringify(withEntityFacts(id, result));
	}

	@SuppressWarnings("unchecked")
	private static void enrichPlaceGeo(Map<String, Object> record, String field, Map<String, GeoPoint> geo) {
		Object value = record.get(field);
		if (geo.isEmpty() || !(value instanceof List))
			return;
		((List<?>) value).stream()
				.map(entity -> (Map<String, Object>) entity)
				.filter(entity -> entity.containsKey("id"))
				.forEach(entity -> {
					GeoPoint point = geo.get(entity.get("id").toString());
					if (point != null)
						entity.put("geo", ImmutableMap.of("lat", point.getLat(), "lon", point.getLon()));
				});
	}

	private static void addAsGeo(Map<String, Object> geometry, Map<String, Object> res) {
		@SuppressWarnings("unchecked")
		List<String> wktList = (List<String>) geometry.get("asWKT");
		if (wktList != null && !wktList.isEmpty()) {
			try {
				Coordinate center = new WKTReader().read(wktList.get(0)).getCentroid().getCoordinate();
				res.put("geo", ImmutableMap.of("lat", center.y, "lon", center.x));
			} catch (ParseException e) {
				Logger.warn("Could not parse WKT geometry: {}", wktList, e);
			}
		}
	}

	private static Stream<JsonNode> stream(JsonNode jsonNode) {
		Iterable<JsonNode> iterable = () -> jsonNode.elements();
		return StreamSupport.stream(iterable.spliterator(), false);
	}

	private static JsonNode withEntityFacts(String id, JsonNode node) {
		JsonNode result = node;
		try {
			Logger.debug("Entity Facts request, index {} type {} id {}", ENTITYFACTS_INDEX, ENTITYFACTS_TYPE, id);
			GetResponse response = CLIENT.prepareGet(ENTITYFACTS_INDEX, ENTITYFACTS_TYPE, id).execute().actionGet();
			if (response.isExists()) {
				JsonNode json = Json.parse(response.getSourceAsString());
				JsonNode depiction = json.get("depiction");
				JsonNode sameAs = json.get("sameAs");
				Map<String, Object> map = addIfExists(result, depiction, sameAs);
				result = Json.toJson(map);
				Logger.debug("Final JSON for {}: {}", id, result);
			} else {
				Logger.debug("No Entity Facts response {} for {}", response.getSourceAsString(), id);
			}
		} catch (Exception e) {
			Logger.error("Could not enrich {} from Entity Facts: {} ({})", id, e.getClass(), e.getMessage());
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> addIfExists(JsonNode result, JsonNode depiction, JsonNode sameAs) {
		Map<String, Object> map = Json.fromJson(result, Map.class);
		if (sameAs != null) {
			List<Map<String, Object>> fromJson = Json.fromJson(sameAs, List.class);
			List<Map<String, Object>> newSameAs = fromJson.stream().map((Map<String, Object> sameAsMap) -> {
				Map<String, Object> collection = (Map<String, Object>) sameAsMap.get("collection");
				collection.put("id", collectionId(sameAsMap.get("@id").toString()));
				sameAsMap.put("id", sameAsMap.get("@id"));
				sameAsMap.remove("@id");
				return sameAsMap;
			}).collect(Collectors.toList());
			if (!map.containsKey("sameAs")) {
				map.put("sameAs", newSameAs);
			} else {
				List<Map<String, Object>> mergedSameAs = new ArrayList<>(newSameAs);
				mergedSameAs.addAll((List<Map<String, Object>>) map.get("sameAs"));
				map.put("sameAs", unique(mergedSameAs));
			}
		}
		if (depiction != null) {
			map.put("depiction", Arrays.asList(new ImmutableMap.Builder<>()
					.put("id", depiction.get("@id"))
					.put("url", depiction.get("url"))
					.put("thumbnail", depiction.get("thumbnail").get("@id"))
					.put("publisher", depiction.get("publisher"))
					.put("creatorName", depiction.get("creator"))
					.put("creditText", depiction.get("creditText"))
					.put("copyrighted", depiction.get("copyrighted").textValue().equals("true"))
					.put("license", stream(depiction, "license").map(license -> ImmutableMap.of(
							"id", license.get("@id"),
							"attributionRequired", license.get("attributionRequired").textValue().equals("true"),
							"name", license.get("name"),
							"abbr", license.get("abbr")))).build()));
		} else {
			Logger.debug("No Entity Facts depiction for {}", result);
		}
		map.put("sameAs", sorted((List<Map<String, Object>>) map.get("sameAs")));
		return map;
	}

	private static Stream<JsonNode> stream(JsonNode depiction, String field) {
		return StreamSupport.stream(
				Spliterators.spliteratorUnknownSize(depiction.get(field).elements(), Spliterator.ORDERED), false);
	}

	private static List<Map<String, Object>> unique(List<Map<String, Object>> sameAs) {
		Map<String, Map<String, Object>> unique = new HashMap<>();
		sameAs.forEach(s -> unique.put(s.get("id").toString(), s));
		return new ArrayList<>(unique.values());
	}

	private static List<Map<String, Object>> sorted(List<Map<String, Object>> result) {
		Collections.sort(result, new Comparator<Map<String, Object>>() {
			@Override
			public int compare(Map<String, Object> o1, Map<String, Object> o2) {
				return o1.get("id").toString().compareTo(o2.get("id").toString());
			}
		});
		return result;
	}

	private static String collectionId(String id) {
		List<String> details = findCollection(id);
		if (details != null) {
			return details.get(0);
		}
		String host = hostOf(id);
		return host == null ? id : id.substring(0, id.indexOf("://")) + "://" + host;
	}

}
