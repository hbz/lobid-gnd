/* Copyright 2017-2018 Fabian Steeg, hbz. Licensed under the EPL 2.0 */

package apps;

import static models.AuthorityResource.ELEMENTSET;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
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
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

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
import com.typesafe.config.ConfigObject;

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

	static final Set<String> NWBIO = loadNwbio();

	private static Set<String> loadNwbio() {
		try (Stream<String> lines = Files.lines(Paths.get("conf/nwbio.txt"))) {
			return lines.collect(Collectors.toSet());
		} catch (IOException e) {
			e.printStackTrace();
			return Collections.emptySet();
		}
	}

	static class ToAuthorityJson extends DefaultStreamPipe<ObjectReceiver<String>> {

		private final XPath xPath = XPathFactory.newInstance().newXPath();
		Set<String> deprecated = new HashSet<>();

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
			String jsonLd = Convert.toJsonLd(id, model, false, deprecated);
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
		String contextUrl = dev ? config("context.dev") : config("context.prod");
		ImmutableMap<String, String> frame = ImmutableMap.of("@type", config("data.superclass"), "@embed", "@always");
		JsonLdOptions options = new JsonLdOptions();
		options.setCompactArrays(true);
		options.setProcessingMode("json-ld-1.1");
		try {
			Model model = preprocess(sourceModel, id, deprecated);
			StringWriter out = new StringWriter();
			RDFDataMgr.write(out, model, Lang.JSONLD);
			Object jsonLd = JsonUtils.fromString(out.toString());
			jsonLd = JsonLdProcessor.frame(jsonLd, new HashMap<>(frame), options);
			jsonLd = JsonLdProcessor.compact(jsonLd, context, options);
			return postprocess(id, contextUrl, jsonLd);
		} catch (Exception e) {
			e.printStackTrace();
			return null;
		}
	}

	private static Model preprocess(Model model, String id, Set<String> deprecated) {
		String academicDegree = ELEMENTSET + "gnd#academicDegree";
		String dateOfBirth = ELEMENTSET + "gnd#dateOfBirth";
		String dateOfDeath = ELEMENTSET + "gnd#dateOfDeath";
		String sameAsOwl = "http://www.w3.org/2002/07/owl#sameAs";
		String sameAsSchema = "http://schema.org/sameAs";
		String preferredName = ELEMENTSET + "gnd#preferredNameFor";
		String variantName = ELEMENTSET + "gnd#variantNameFor";
		String rdfSyntax = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
		String type = rdfSyntax + "type";
		String label = "http://www.w3.org/2000/01/rdf-schema#label";
		String gnd = ELEMENTSET + "gnd#";
		String collection = ELEMENTSET + "dnb#isDescribedIn";
		String deprecatedUri = ELEMENTSET + "dnb#deprecatedUri";
		String describedBy = "http://www.w3.org/2007/05/powder-s#describedby";
		Set<Statement> toRemove = new HashSet<>();
		Set<Statement> toAdd = new HashSet<>();
		String contextAsString = context.toString();
		model.listStatements().forEachRemaining(statement -> {
			String s = statement.getSubject().toString();
			String p = statement.getPredicate().toString();
			RDFNode o = statement.getObject();
			if (p.equals(deprecatedUri) && !s.equals(o.toString())) {
				deprecated.add(o.toString().substring(AuthorityResource.GND_PREFIX.length()));
			}
			if (o.isURIResource()) {
				if (s.equals(o.toString())) { // remove self-ref statements
					toRemove.add(statement);
				} else {
					if (p.equals(sameAsOwl)) {
						// Add `collection` details for `sameAs`
						// See https://github.com/hbz/lobid-gnd/issues/69
						Statement collectionStatement = model.createStatement(model.createResource(o.toString()),
								model.createProperty(collection), model.createResource(collectionId(o.toString())));
						toAdd.add(collectionStatement);
						toAdd.addAll(collectionDetails(o.toString(), model));
						// owl->schema:sameAs,https://github.com/hbz/lobid-gnd/issues/185
						toRemove.add(statement);
						toAdd.add(model.createStatement(statement.getSubject(), model.createProperty(sameAsSchema), o));
					} else if (!p.equals(describedBy)) {
						// Add `label` statement for any link
						// See https://github.com/hbz/lobid-gnd/issues/85
						// See https://github.com/hbz/lobid-gnd/issues/24
						Statement labelStatement = model//
								.createLiteralStatement(//
										model.createResource(o.toString()), //
										model.createProperty(label), //
										GndOntology.label(o.toString()));
						toAdd.add(labelStatement);
					}
				}
			}
			if (p.equals(academicDegree) && o.isURIResource()) {
				// See https://github.com/hbz/lobid-gnd/commit/2cb4b9b
				replaceObjectLiteral(model, statement, o.toString(), toRemove, toAdd);
			} else if ((p.equals(dateOfBirth) || p.equals(dateOfDeath)) //
					&& o.isLiteral() && o.asLiteral().getDatatypeURI() != null) {
				// See https://github.com/hbz/lobid-gnd/commit/2cb4b9b
				replaceObjectLiteral(model, statement, o.asLiteral().getString(), toRemove, toAdd);
			} else if ((p.equals(sameAsOwl)) //
					&& o.isLiteral() && o.asLiteral().getDatatypeURI() != null) {
				// See https://github.com/hbz/lobid-gnd/commit/00ca2a6
				toRemove.add(statement);
				// owl->schema:sameAs,https://github.com/hbz/lobid-gnd/issues/185
				toAdd.add(model.createStatement(statement.getSubject(), model.createProperty(sameAsSchema),
						model.createResource(o.asLiteral().getString())));
			} else if (p.startsWith(preferredName) || p.startsWith(variantName)) {
				// See https://github.com/hbz/lobid-gnd/issues/3
				toRemove.add(statement);
				String general = p//
						.replaceAll("preferredNameFor[^\"]+", "preferredName")
						.replaceAll("variantNameFor[^\"]+", "variantName");
				RDFNode object = o.asLiteral().getLanguage().isEmpty() ? o
						: model.createLiteral(o.asLiteral().getValue().toString());
				toAdd.add(model.createStatement(statement.getSubject(), model.createProperty(general), object));
			} else if (p.equals(type) && o.toString().startsWith(gnd)) {
				// https://github.com/hbz/lobid-gnd/issues/1#issuecomment-312597639
				if (s.equals(AuthorityResource.GND_PREFIX + id)) {
					toAdd.add(model.createStatement(statement.getSubject(), statement.getPredicate(),
							model.createResource(config("data.superclass"))));
				}
				// See https://github.com/hbz/lobid-gnd/issues/2
				String newType = secondLevelTypeFor(gnd, o.toString());
				if (newType != null) {
					toAdd.add(model.createStatement(statement.getSubject(), statement.getPredicate(),
							model.createResource(newType)));
				}
			} else if (!toRemove.contains(statement) && !p.startsWith(rdfSyntax) && !contextAsString.contains(p)) {
					Logger.error("Skipping statement, predicate not found in context: {}", statement);
					toRemove.add(statement);
			}
		});
		toRemove.stream().forEach(e -> model.remove(e));
		toAdd.stream().forEach(e -> model.add(e));
		return model;
	}

	private static List<Statement> collectionDetails(String resourceId, Model model) {
		Map<String, Object> collections = CONFIG.getObject("collections").unwrapped();
		for (String key : collections.keySet()) {
			if (resourceId.startsWith(key)) {
				@SuppressWarnings("unchecked")
				List<String> details = (List<String>) collections.get(key);
				List<String> properties = CONFIG.getStringList("collections.properties");
				List<Statement> result = IntStream.range(0, properties.size())
						.mapToObj(i -> model.createStatement(//
								model.createResource(details.get(0)), //
								model.createProperty(properties.get(i)), //
								model.createLiteral(details.get(i + 1))))
						.collect(Collectors.toList());
				return result;
			}
		}
		Logger.warn("No collection details found for {}", resourceId);
		return Collections.emptyList();

	}

	private static String secondLevelTypeFor(String gnd, String type) {
		String key = type.substring(gnd.length());
		ConfigObject object = CONFIG.getObject("types");
		return object.containsKey(key) ? gnd + object.get(key).unwrapped().toString() : null;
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

	private static String postprocess(String id, String contextUrl, Object jsonLd) {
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
			result = Json.toJson(res);
		}
		return Json.stringify(withEntityFacts(id, result));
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
			String index = config("index.entityfacts.index");
			String type = config("index.entityfacts.type");
			Logger.debug("Entity Facts request, index {} type {} id {}", index, type, id);
			GetResponse response = CLIENT.prepareGet(index, type, id).execute().actionGet();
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
		Map<String, Object> collections = CONFIG.getObject("collections").unwrapped();
		for (String key : collections.keySet()) {
			if (id.startsWith(key)) {
				@SuppressWarnings("unchecked")
				String collectionId = ((List<String>) collections.get(key)).get(0);
				return collectionId;
			}
		}
		URI uri = URI.create(id);
		return uri.getScheme() + "://" + uri.getHost();
	}

}
