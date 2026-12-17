package models;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.elasticsearch.common.geo.GeoPoint;
import org.junit.Assert;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

import apps.Convert;
import play.libs.Json;

public class ModelTest {

  private static final Map<String, GeoPoint> GEO = Convert.loadGeoLookup("test/data/geo.jsonl.gz");

	@Test
	public void testModelCreation() {
		String jsonLd = jsonLdFor("4074335-4");
		JsonNode json = Json.parse(jsonLd);
		AuthorityResource res = new AuthorityResource(json);
		Assert.assertNotNull(res.getId());
		Assert.assertNotNull(res.getType());
		Assert.assertEquals(new GeoPoint(51.508530, -0.125740), res.location());
	}

	@Test
	public void testModelCreationPolygonLocation() {
		Assert.assertEquals(new GeoPoint(47.659166, 8.876111),
				new AuthorityResource(Json.parse(jsonLdFor("4057120-8"))).location());
	}

	@Test
	public void testGeoForPoint() throws IOException {
		JsonNode entity = Json.parse(jsonLdFor("4074335-4"));
		Assert.assertEquals(51.508530, entity.get("geo").get("lat").asDouble(), 1e-6);
		Assert.assertEquals(-0.125740, entity.get("geo").get("lon").asDouble(), 1e-6);
	}

	@Test
	public void testGeoForPolygon() throws IOException {
		JsonNode entity = Json.parse(jsonLdFor("4057120-8"));
		Assert.assertEquals(47.659166, entity.get("geo").get("lat").asDouble(), 1e-6);
		Assert.assertEquals(8.867778, entity.get("geo").get("lon").asDouble(), 1e-6);
	}

	@Test
	public void testPlaceOfBirthGeo() {
		JsonNode place = Json.parse(jsonLdFor("100002617", GEO)).get("placeOfBirth").get(0);
		Assert.assertEquals(30.062629, place.get("geo").get("lat").asDouble(), 1e-6);
		Assert.assertEquals(31.249669, place.get("geo").get("lon").asDouble(), 1e-6);
	}

	@Test
	public void testPlaceOfDeathGeo() {
		JsonNode place = Json.parse(jsonLdFor("100019552", GEO)).get("placeOfDeath").get(0);
		Assert.assertEquals(48.52266, place.get("geo").get("lat").asDouble(), 1e-6);
		Assert.assertEquals(9.05222, place.get("geo").get("lon").asDouble(), 1e-6);
	}

	@Test
	public void testPlaceOfActivityGeo() {
		JsonNode place = Json.parse(jsonLdFor("100019552", GEO)).get("placeOfActivity").get(0);
		Assert.assertEquals(49.385555, place.get("geo").get("lat").asDouble(), 1e-6);
		Assert.assertEquals(11.357222, place.get("geo").get("lon").asDouble(), 1e-6);
	}

	@Test
	public void testPlaceReferenceWithoutGeo() {
		JsonNode place = Json.parse(jsonLdFor("118624822", GEO)).get("placeOfBirth").get(0);
		Assert.assertNull(place.get("geo"));
	}

	public static String jsonLdFor(String id) {
		return jsonLdFor(id, Collections.emptyMap());
	}

  public static String jsonLdFor(String id, Map<String, GeoPoint> geo) {
		try {
			Model sourceModel = ModelFactory.createDefaultModel();
			String ttl = Files.readAllLines(Paths.get(new File("test/ttl/" + id + ".ttl").toURI())).stream()
					.collect(Collectors.joining("\n"));
			sourceModel.read(new BufferedReader(new StringReader(ttl)), null, "TTL");
			return Convert.toJsonLd(id, sourceModel, true, new HashSet<>(), geo);
		} catch (IOException e) {
			e.printStackTrace();
		}
		return null;
	}
}
