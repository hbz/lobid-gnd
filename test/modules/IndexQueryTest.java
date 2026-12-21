package modules;

import static org.hamcrest.core.IsEqual.equalTo;
import static org.junit.Assert.assertThat;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.elasticsearch.action.search.SearchPhaseExecutionException;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.common.geo.GeoPoint;
import org.elasticsearch.index.query.GeoBoundingBoxQueryBuilder;
import org.elasticsearch.index.query.QueryBuilders;
import org.junit.Assert;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

import models.AuthorityResource;
import models.GndOntology;
import play.Logger;
import play.libs.Json;

public class IndexQueryTest extends IndexTest {

	@Test
	public void testIndexData() {
		Assert.assertTrue("Index data file should exist", new File(PATH).exists());
		Logger.info("Indexed from: " + PATH);
	}

	@Test
	public void testTotalHits() {
		Assert.assertEquals(TTL_TEST_FILES.length, index.query("*").getHits().getTotalHits());
	}

	@Test
	public void testFieldQuery() {
		Assert.assertEquals(1, index.query("böll").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("preferredName:\"Weizenbaum, Joseph\"").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("preferredName:\"weizenbaum, joseph\"").getHits().getTotalHits());
		Assert.assertEquals(0, index.query("id:\"Weizenbaum, Joseph\"").getHits().getTotalHits());
		Assert.assertEquals(2, index.query("preferredName:\"Erdmann, Elisabeth von\"").getHits().getTotalHits());
	}

	@Test
	public void testGeoBoundingBoxQuery() {
		GeoBoundingBoxQueryBuilder centralEurope = QueryBuilders.geoBoundingBoxQuery("geo")
				.setCorners(new GeoPoint(54.5, 5.0), new GeoPoint(47.0, 15.0));
		SearchResponse response = index.query(centralEurope, "", null, "", 0, 10);
		Assert.assertEquals(3, response.getHits().getTotalHits());
		Set<String> labels = Stream.of(response.getHits().getHits())
				.map(hit -> Json.parse(hit.getSourceAsString()).get("preferredName").asText())
				.collect(Collectors.toSet());
		Assert.assertTrue(labels.contains("Aachen"));
		Assert.assertTrue(labels.contains("Berlin"));
		Assert.assertTrue(labels.contains("Stein am Rhein"));
		Assert.assertFalse(labels.contains("London"));
	}

	@Test
	public void testPlaceOfBirthGeoBoundingBoxQuery() {
		// Bounding box covering Germany
		GeoBoundingBoxQueryBuilder germany = QueryBuilders.geoBoundingBoxQuery("placeOfBirth.geo")
				.setCorners(new GeoPoint(55.0, 5.8), new GeoPoint(47.0, 15.1));
		SearchResponse response = index.query(germany, "", null, "", 0, 10);
		Assert.assertEquals(8, response.getHits().getTotalHits());
		Set<String> identifiers = Stream.of(response.getHits().getHits())
				.map(hit -> Json.parse(hit.getSourceAsString()).get("gndIdentifier").asText())
				.collect(Collectors.toSet());
		Assert.assertEquals(new HashSet<>(Arrays.asList("100019552", "104278870", "1060152614", "118512676",
					"118540238", "118820591", "120116766", "1308401809")), identifiers);
	}

	@Test
	public void testPlaceOfDeathGeoBoundingBoxQuery() {
		// Small box around Tübingen
		GeoBoundingBoxQueryBuilder tubingen = QueryBuilders.geoBoundingBoxQuery("placeOfDeath.geo")
				.setCorners(new GeoPoint(48.6, 8.9), new GeoPoint(48.4, 9.2));
		SearchResponse response = index.query(tubingen, "", null, "", 0, 10);
		Assert.assertEquals(1, response.getHits().getTotalHits());
		Assert.assertEquals("100019552",
				Json.parse(response.getHits().getHits()[0].getSourceAsString()).get("gndIdentifier").asText());
	}

	@Test
	public void testPlaceOfActivityGeoBoundingBoxQuery() {
		// Bounding box covering Altdorf b. Nürnberg, Leipzig, and Weimar
		GeoBoundingBoxQueryBuilder centralGermany = QueryBuilders.geoBoundingBoxQuery("placeOfActivity.geo")
				.setCorners(new GeoPoint(51.5, 10.5), new GeoPoint(49.0, 13.0));
		SearchResponse response = index.query(centralGermany, "", null, "", 0, 10);
		Assert.assertEquals(3, response.getHits().getTotalHits());
		Set<String> identifiers = Stream.of(response.getHits().getHits())
				.map(hit -> Json.parse(hit.getSourceAsString()).get("gndIdentifier").asText())
				.collect(Collectors.toSet());
		Assert.assertEquals(new HashSet<>(Arrays.asList("100019552", "104278870", "118540238")), identifiers);
	}

	@Test
	public void testLocationPointQuery() {
		SearchResponse response = index.query("*", "", "52.5,13.416669", "", 0, 10);
		Assert.assertEquals(2, response.getHits().getTotalHits());
		Set<String> identifiers = Stream.of(response.getHits().getHits())
				.map(hit -> Json.parse(hit.getSourceAsString()).get("gndIdentifier").asText())
				.collect(Collectors.toSet());
		Assert.assertEquals(new HashSet<>(Arrays.asList("118820591", "4005728-8")), identifiers);
	}

	@Test
	public void testLocationPointGeohashQuery() {
		SearchResponse response = index.query("*", "", "u33d9m3d", "", 0, 10);
		Assert.assertEquals(2, response.getHits().getTotalHits());
	}

	@Test
	public void testLocationTwoPointsQuery() {
		SearchResponse response = index.query("*", "", "52.5,13.416669 51.50853,-0.12574", "", 0, 10);
		Assert.assertEquals(3, response.getHits().getTotalHits());
		Set<String> identifiers = Stream.of(response.getHits().getHits())
				.map(hit -> Json.parse(hit.getSourceAsString()).get("gndIdentifier").asText())
				.collect(Collectors.toSet());
		Assert.assertEquals(new HashSet<>(Arrays.asList("118820591", "4005728-8", "4074335-4")), identifiers);
	}

	@Test
	public void testLocationPolygonQuery() {
		SearchResponse response = index.query("*", "", "53.0,14.0 50.0,11.0 53.0,11.0", "", 0, 10);
		Assert.assertEquals(3, response.getHits().getTotalHits());
		Set<String> identifiers = Stream.of(response.getHits().getHits())
				.map(hit -> Json.parse(hit.getSourceAsString()).get("gndIdentifier").asText())
				.collect(Collectors.toSet());
		Assert.assertEquals(new HashSet<>(Arrays.asList("118540238", "118820591", "4005728-8")), identifiers);
	}

	@Test
	public void testLocationPolygonGeohashQuery() {
		SearchResponse response = index.query("*", "", "u33vw u0zu6 u1rvd", "", 0, 10);
		Assert.assertEquals(3, response.getHits().getTotalHits());
		Set<String> identifiers = Stream.of(response.getHits().getHits())
				.map(hit -> Json.parse(hit.getSourceAsString()).get("gndIdentifier").asText())
				.collect(Collectors.toSet());
		Assert.assertEquals(new HashSet<>(Arrays.asList("118540238", "118820591", "4005728-8")), identifiers);
	}

	@Test
	public void testLocationCombinedWithQueryString() {
		Assert.assertEquals(1, index.query("weizenbaum", "", "52.5,13.416669", "", 0, 10).getHits().getTotalHits());
		Assert.assertEquals(0, index.query("weizenbaum", "", "51.50853,-0.12574", "", 0, 10).getHits().getTotalHits());
	}

	@Test
	public void testDateQuery() {
		Assert.assertEquals(17, index.query("dateOfBirth:*").getHits().getTotalHits());
		Assert.assertEquals(5, index.query("dateOfBirth:[* TO 1750]").getHits().getTotalHits());
		Assert.assertEquals(9, index.query("dateOfDeath:*").getHits().getTotalHits());
		Assert.assertEquals(2, index.query("dateOfDeath:[* TO 1750]").getHits().getTotalHits());
		Assert.assertEquals(2, index.query("dateOfPublication:*").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("dateOfPublication:[1950 TO 1960]").getHits().getTotalHits());
	}

	@Test
	public void testBooleanSearch() {
		Assert.assertEquals(1, index.query("twain schriftsteller").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("twain AND schriftsteller").getHits().getTotalHits());
		Assert.assertEquals(7, index.query("twain OR schriftsteller").getHits().getTotalHits());
	}

	@Test
	public void testSlashInQuery() {
		Assert.assertEquals(1, index.query("Hauptschule / Lehrer").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("/[Hh]auptschulen?/").getHits().getTotalHits());
	}

	@Test
	public void testContextQuery() {
		Assert.assertEquals(0, index.query("context.jsonld").getHits().getTotalHits());
	}

	@Test
	public void testPerfectFieldMatch() {
		SearchResponse response = index.query("london");
		Assert.assertEquals(2, response.getHits().getTotalHits());
		AuthorityResource resource = new AuthorityResource(
				Json.parse(response.getHits().getHits()[0].getSourceAsString()));
		Assert.assertEquals("London", resource.preferredName);
	}

	@Test
	public void testBoosting() {
		Assert.assertEquals("118624822", firstHit(index.query("Mark Twain")));
		Assert.assertEquals("118624822", firstHit(index.query("118624822")));
	}

	private String firstHit(SearchResponse searchResponse) {
		Assert.assertFalse("Hits should not be empty for response: " + searchResponse.toString(),
				searchResponse.getHits().getTotalHits() == 0);
		JsonNode json = Json.parse(searchResponse.getHits().getAt(0).getSourceAsString());
		JsonNode id = json.get("gndIdentifier");
		Assert.assertNotNull("First hit should have an ID", id);
		return id.asText();
	}

	@Test
	public void testAggregations() {
		Set<String> keySet = index.query("*").getAggregations().asMap().keySet();
		Assert.assertTrue(keySet.contains("type"));
		Assert.assertTrue(keySet.contains("gndSubjectCategory.id"));
		Assert.assertTrue(keySet.contains("geographicAreaCode.id"));
		Assert.assertTrue(keySet.contains("professionOrOccupation.id"));
		Assert.assertTrue(keySet.contains("dateOfBirth"));
	}

	@Test
	public void testGndOntologyIndexLabel() throws FileNotFoundException {
		assertThat(GndOntology.label("https://d-nb.info/gnd/118820591"), equalTo("Weizenbaum, Joseph"));
	}

	@Test
	public void testNgram() {
		SearchResponse response = index.query("weizen");
		Assert.assertEquals(1, response.getHits().getTotalHits());
		AuthorityResource resource = new AuthorityResource(
				Json.parse(response.getHits().getHits()[0].getSourceAsString()));
		Assert.assertEquals("Weizenbaum, Joseph", resource.preferredName);
	}

	@Test
	public void testNoStemming() {
		Assert.assertEquals(0, index.query("namenlose").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("namenlosen").getHits().getTotalHits());
	}

	@Test
	public void testSort() {
		Assert.assertEquals("Abudacnus, Josephus", first("id").preferredName);
		Assert.assertEquals("Aachen", first("preferredName.keyword").preferredName);
		Assert.assertEquals("Aachen", first("preferredName.keyword:asc").preferredName);
		Assert.assertNotEquals("Aachen", first("preferredName.keyword:desc").preferredName);
	}

	@Test
	public void testAsciiFoldingPreferredName() {
		Assert.assertEquals(1, index.query("Chór").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("preferredName:Chór").getHits().getTotalHits());
		Assert.assertEquals(0, index.query("preferredName:Chor").getHits().getTotalHits());
		Assert.assertEquals(1, index.query("preferredName.ascii:Chor").getHits().getTotalHits());
	}

	@Test
	public void testAsciiFoldingVariantName() {
		Assert.assertEquals(2, index.query("Panǆić").getHits().getTotalHits());
		Assert.assertEquals(2, index.query("variantName:Panǆić").getHits().getTotalHits());
		Assert.assertEquals(0, index.query("variantName:Pandzic").getHits().getTotalHits());
		Assert.assertEquals(2, index.query("variantName.ascii:Pandzic").getHits().getTotalHits());
	}

	private AuthorityResource first(String sort) {
		return new AuthorityResource(
				Json.parse(index.query("*", "", sort, 0, 10).getHits().getHits()[0].getSourceAsString()));
	}

	@Test(expected = SearchPhaseExecutionException.class)
	public void testInvalidQuery() {
		index.query("++test");
	}

}
