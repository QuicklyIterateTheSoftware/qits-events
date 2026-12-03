package eu.wohlben.qits.events.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.events.stream.FakeSubscriber;
import eu.wohlben.qits.events.stream.SseReader;
import eu.wohlben.qits.events.testdb.EmbeddedPg;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The surface of the <em>packaged artifact</em> — the fast-jar under {@code ./mvnw verify
 * -DskipITs=false}, the GraalVM binary under {@code -Dnative} — because that is the only place a
 * whole class of failure is visible.
 *
 * <p>Every other test here is a {@code @QuarkusTest}: it augments and runs in the build JVM, with
 * the full classpath present, reflection unrestricted and its datasource keys handed to it by a
 * config source. The probe list:
 *
 * <ul>
 *   <li>{@code /events/api/<real>} → the API's own answer; {@code /events/api/nope} → 404.
 *   <li>the readiness endpoint the deployer's health gate curls, at the address the deployment
 *       assumes
 *   <li>{@code /events/stream}: a plain GET → 404, and the upgrade → a working socket.
 *       websockets-next claims only the <em>handshake</em>, and registers the endpoint at
 *       augmentation, so "did the endpoint survive the native image?" is a question for the
 *       artifact.
 *   <li>{@code /events/api/stream}, the SSE transport of the same fan-out → answered as a stream,
 *       never as a page.
 * </ul>
 *
 * <p>ITs are skipped by default ({@code skipITs} in the root pom) because they need a `package`. Ask
 * for them explicitly.
 */
@QuarkusIntegrationTest
@TestProfile(PackagedSurfaceIT.PackagedUnderTarget.class)
public class PackagedSurfaceIT {

  /** The publisher the suite's writes name — required on write since qits-1771. */
  private static final String PUBLISHER = "eu.wohlben.qits:qits-events-test";

  /**
   * Hands the launched artifact a database the way a deployment does — as the generic resource
   * triple, not as the datasource keys. The events jar ships {@code
   * jdbc.url=${QITS_RESOURCE_DB_URL}} and its two siblings, so supplying the variables leaves the
   * <b>shipped</b> expression itself under test (the AUTO_SERVER lesson, applied to what replaced
   * that URL). Expression expansion reads the whole config, and these overrides reach the launched
   * process as system properties, so the same three names resolve.
   *
   * <p>The database is an embedded postgres this JVM starts, on a name of its own so this IT and
   * {@code PackagedLogBridgeIT} cannot write into each other's schema. <b>Its url travels through a
   * system property rather than a static field</b>: a test profile is instantiated in more than one
   * classloader, so a field written by one copy is not the field the other reads, while the process
   * has exactly one property table.
   */
  public static class PackagedUnderTarget implements QuarkusTestProfile {

    /** Where the url is parked for whichever copy of this class is asked second. */
    private static final String URL_PROPERTY = "qits.test.packaged-surface-it.db-url";

    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "QITS_RESOURCE_DB_URL", databaseUrl(),
          "QITS_RESOURCE_DB_USERNAME", EmbeddedPg.USER,
          "QITS_RESOURCE_DB_PASSWORD", EmbeddedPg.PASSWORD);
    }

    private static synchronized String databaseUrl() {
      String recorded = System.getProperty(URL_PROPERTY);
      if (recorded != null) {
        return recorded;
      }
      // localhost resolves for the launched process too — it is a child of this JVM on this host.
      String url = EmbeddedPg.url("events_packaged_it");
      System.setProperty(URL_PROPERTY, url);
      return url;
    }
  }

  /**
   * The socket's absolute literal. {@code /events/stream} does not follow {@code quarkus.rest.path}
   * — it carries the segment itself — and it is the address a publisher's config derives, so it is
   * spelled here in full rather than built from a relative one.
   */
  @TestHTTPResource("/events/stream")
  URI stream;

  /**
   * The SSE stream's address, which is <em>derived</em> rather than literal: {@code
   * quarkus.rest.path} plus the resource's own {@code @Path("/stream")}. Spelled here whole for the
   * same reason the socket's is — this is the address a browser opens, and either half moving is a
   * regression no {@code @QuarkusTest} can see.
   */
  @TestHTTPResource("/events/api/stream")
  URI sseStream;

  @Test
  public void realRoutesAnswerAndAMistypedOneIsFourOhFour() {
    given().when().get("/events/api/events").then().statusCode(200).contentType(ContentType.JSON);
    given().when().get("/events/api/nope").then().statusCode(404);
  }

  @Test
  public void theVocabularyRouteAnswersJson() {
    // /events/api/events/names is a literal beside the /{id} template: JAX-RS could match the
    // template instead (404, "Event not found: names").
    given()
        .contentType(ContentType.JSON)
        .body(
            "{\"name\":\"PackagedVocabulary\",\"occurredAt\":\"2026-07-31T09:00:00Z\",\"publisher\":\""
                + PUBLISHER
                + "\"}")
        .when()
        .post("/events/api/events")
        .then()
        .statusCode(200);

    given()
        .when()
        .get("/events/api/events/names")
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("names", org.hamcrest.Matchers.hasItem("PackagedVocabulary"));
  }

  @Test
  public void aPageOfTheLogStopsAtTheLimitAndSaysWhereToResume() {
    // On the artifact because the page is a Flyway-migrated index away from being a scan, and
    // because `nextCursor` is the one field the events page's "load more" is built on: an omit-nulls mapper
    // or a dropped record component would leave a client unable to tell "no more" from "no field".
    String mark = "packaged-page-" + System.nanoTime();
    for (int i = 1; i <= 3; i++) {
      given()
          .contentType(ContentType.JSON)
          .body(
              "{\"name\":\"PackagedPage\",\"occurredAt\":\"2026-0"
                  + i
                  + "-01T00:00:00Z\",\"payload\":\"{\\\"mark\\\":\\\""
                  + mark
                  + "\\\"}\",\"publisher\":\""
                  + PUBLISHER
                  + "\"}")
          .when()
          .post("/events/api/events")
          .then()
          .statusCode(200);
    }

    String cursor =
        given()
            .queryParam("q", mark)
            .queryParam("limit", 2)
            .when()
            .get("/events/api/events")
            .then()
            .statusCode(200)
            .body("events", org.hamcrest.Matchers.hasSize(2))
            .body("nextCursor", org.hamcrest.Matchers.notNullValue())
            .extract()
            .path("nextCursor");

    given()
        .queryParam("q", mark)
        .queryParam("limit", 2)
        .queryParam("cursor", cursor)
        .when()
        .get("/events/api/events")
        .then()
        .statusCode(200)
        .body("events", org.hamcrest.Matchers.hasSize(1))
        .body("$", org.hamcrest.Matchers.hasKey("nextCursor"))
        .body("nextCursor", org.hamcrest.Matchers.nullValue());
  }

  @Test
  public void theReadinessEndpointIsWhereTheDeploymentLooksForIt() {
    given()
        .when()
        .get("/events/q/health/ready")
        .then()
        .statusCode(200)
        .body("status", org.hamcrest.Matchers.equalTo("UP"));
  }

  @Test
  public void theApiDocumentAndItsUiAreServedUnderTheSegment() {
    // Both live under quarkus.http.non-application-root-path, which sits OUTSIDE quarkus.rest.path
    // and carries /events on its own.
    given().when().get("/events/q/openapi").then().statusCode(200);
    given().when().get("/events/q/swagger-ui/").then().statusCode(200);
  }

  @Test
  public void anEventRoundTripsThroughFlywayAndPanacheOnTheShippedDatasource() {
    String id =
        given()
            .contentType(ContentType.JSON)
            .body(
                "{\"name\":\"Packaged surface\",\"occurredAt\":\"2026-07-31T09:00:00Z\",\"publisher\":\""
                    + PUBLISHER
                    + "\"}")
            .when()
            .post("/events/api/events")
            .then()
            .statusCode(200)
            .extract()
            .path("event.id");

    given()
        .when()
        .get("/events/api/events/" + id)
        .then()
        .statusCode(200)
        .body("event.name", org.hamcrest.Matchers.equalTo("Packaged surface"));

    // The round trip above would look identical against any database at all, so read the row back
    // out of the postgres this JVM handed the process through ${QITS_RESOURCE_DB_URL}. That is the
    // whole claim: the shipped expression resolved, Flyway's migration survived as a classpath
    // resource (exactly the shape a native image drops), and the table it created is the one the
    // request wrote into.
    assertTrue(rowExists(id), "the packaged process must have written into the resource database");
  }

  private static boolean rowExists(String id) {
    String url = EmbeddedPg.url("events_packaged_it");
    try (Connection connection =
            DriverManager.getConnection(url, EmbeddedPg.USER, EmbeddedPg.PASSWORD);
        PreparedStatement query =
            connection.prepareStatement("select 1 from event where id = ?")) {
      query.setString(1, id);
      try (ResultSet found = query.executeQuery()) {
        return found.next();
      }
    } catch (Exception e) {
      throw new IllegalStateException("could not read the resource database back", e);
    }
  }

  @Test
  public void aPlainGetOnTheSocketPathIsFourOhFour() {
    // websockets-next claims the UPGRADE and nothing else, so a GET with no Upgrade header reaches
    // no socket route at all. A subscriber handed a page parses it as data; 404 is the answer.
    given().when().get("/events/stream").then().statusCode(404);
    given().when().get("/events/stream/nope").then().statusCode(404);
  }

  @Test
  public void theSseStreamIsNeverAnsweredAsAPage() throws Exception {
    // A refusal is a short body, an opened stream is text/event-stream; neither is a page, which a
    // browser's EventSource would parse as a broken stream and retry forever.
    //
    // Read through SseReader rather than RestAssured on purpose: if the door is open this response
    // NEVER ENDS, and a blocking client would hang the suite rather than fail it.
    try (SseReader reader = SseReader.open(sseStream)) {
      String head = reader.contentType() + "\n" + firstLines(reader);
      assertFalse(
          reader.contentType().startsWith("text/html"),
          "the SSE stream path must not answer as a page; got: " + head);
    }

    given().when().get("/events/api/stream/nope").then().statusCode(404);
  }

  /** Whatever the process said first, bounded so a stream that never ends cannot hang this. */
  private static String firstLines(SseReader reader) throws InterruptedException {
    StringBuilder head = new StringBuilder();
    for (int i = 0; i < 8; i++) {
      String line = reader.nextLine(Duration.ofSeconds(2));
      if (line == null) {
        break;
      }
      head.append(line).append('\n');
    }
    return head.toString();
  }

  @Test
  public void theStreamIsOnTheArtifactsRouterAndPushesWhatThePublishWrote() throws Exception {
    // The upgrade half of the socket: the endpoint is registered at AUGMENTATION, so under -Dnative this is where "the extension is
    // native-image supported" stops being a claim. A dropped route fails the upgrade with a 404
    // instead, and every subscriber would otherwise see only a stream that never says anything.
    String signature = "PackagedProbe" + System.nanoTime();
    String envelope =
        "{\"name\":\""
            + signature
            + "\",\"occurredAt\":\"2026-07-31T12:46:03Z\",\"payload\":\"{\\\"probe\\\":true}\","
            + "\"description\":null,\"publisher\":\""
            + PUBLISHER
            + "\"}";

    try (FakeSubscriber subscriber = FakeSubscriber.dial(stream)) {
      subscriber.subscribe(signature);
      // The protocol has no ack and there is no bean to inspect from out here — the app under test
      // is another process. So a fresh event is published until one of them lands as a frame: each
      // attempt is its own UUID and therefore its own create, and a create is what pushes.
      String frame = null;
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (frame == null && System.nanoTime() < deadline) {
        given()
            .contentType(ContentType.JSON)
            .body(envelope)
            .when()
            .put("/events/api/events/" + UUID.randomUUID())
            .then()
            .statusCode(201);
        frame = subscriber.next(Duration.ofSeconds(2));
      }
      assertNotNull(frame, "the packaged artifact's stream pushed nothing");
      assertTrue(frame.contains("\"name\":\"" + signature + "\""), frame);
      assertTrue(frame.contains("\"payload\":\"{\\\"probe\\\":true}\""), frame);
      // The envelope above never mentions parentId or environment — both optional — and the frame
      // carries them as explicit nulls all the same, beside the publisher it did name. Both halves
      // of the compatibility clause in one assertion, on the artifact.
      assertTrue(frame.contains("\"parentId\":null"), frame);
      assertTrue(frame.contains("\"environment\":null"), frame);
      assertTrue(frame.contains("\"publisher\":\"" + PUBLISHER + "\""), frame);
    }
  }

  @Test
  public void theIdempotentPublishAnswersTwoOhOneThenTwoHundredThenFourHundred() {
    // On the artifact rather than only in a @QuarkusTest, because this is also the only place the
    // payload, parent_id, environment and publisher columns are exercised against the provisioned database
    // through Flyway's real migration resources — the shape a native image drops silently.
    //
    // The envelope carries parentId, environment and publisher here for exactly that reason: a migration that
    // never ran, a column MapStruct maps by a name the native image dropped, or an omit-nulls
    // mapper are all invisible to a @QuarkusTest and all fatal to the publisher that ships next.
    String parent = UUID.randomUUID().toString();
    String id = UUID.randomUUID().toString();
    String envelope =
        "{\"name\":\"PackagedPublish\",\"occurredAt\":\"2026-07-31T12:46:03Z\","
            + "\"payload\":\"{\\\"repoId\\\":\\\"qits-events\\\"}\",\"description\":null,"
            + "\"environment\":\"dev\",\"publisher\":\"eu.wohlben.qits:qits-ci-service\","
            + "\"parentId\":\""
            + parent
            + "\"}";

    given()
        .contentType(ContentType.JSON)
        .body(envelope)
        .when()
        .put("/events/api/events/" + id)
        .then()
        .statusCode(201)
        .body("event.payload", org.hamcrest.Matchers.equalTo("{\"repoId\":\"qits-events\"}"))
        .body("event.parentId", org.hamcrest.Matchers.equalTo(parent))
        .body("event.environment", org.hamcrest.Matchers.equalTo("dev"))
        .body("event.publisher", org.hamcrest.Matchers.equalTo("eu.wohlben.qits:qits-ci-service"));

    given()
        .contentType(ContentType.JSON)
        .body(envelope)
        .when()
        .put("/events/api/events/" + id)
        .then()
        .statusCode(200);

    // Read back through the list route's ?parentId= filter, which is the read model this feature
    // adds and the one query the V3 index exists for. The parent itself was never published — a
    // dangling cause is data, so the children query answers about it all the same.
    given()
        .queryParam("parentId", parent)
        .when()
        .get("/events/api/events")
        .then()
        .statusCode(200)
        .body("events.id", org.hamcrest.Matchers.contains(id));

    // ... and through ?environment=, the tier read model, against the real V2 column and its index.
    given()
        .queryParam("environment", "dev")
        .queryParam("name", "PackagedPublish")
        .when()
        .get("/events/api/events")
        .then()
        .statusCode(200)
        .body("events.id", org.hamcrest.Matchers.hasItem(id));

    given()
        .contentType(ContentType.JSON)
        .body(envelope.replace("qits-events\\\"}", "somebody-else\\\"}"))
        .when()
        .put("/events/api/events/" + id)
        .then()
        .statusCode(400);

    // The cause is inside the comparison too: one id may not be re-published under another parent.
    given()
        .contentType(ContentType.JSON)
        .body(envelope.replace(parent, UUID.randomUUID().toString()))
        .when()
        .put("/events/api/events/" + id)
        .then()
        .statusCode(400);

    given()
        .contentType(ContentType.JSON)
        .body(envelope)
        .when()
        .put("/events/api/events/not-a-uuid")
        .then()
        .statusCode(400);

    // The publisher is required (qits-1771): bean validation has to survive the native image too,
    // or an unattributed write would land a row instead of answering 400.
    given()
        .contentType(ContentType.JSON)
        .body(envelope.replace(",\"publisher\":\"eu.wohlben.qits:qits-ci-service\"", ""))
        .when()
        .put("/events/api/events/" + UUID.randomUUID())
        .then()
        .statusCode(400)
        .body(org.hamcrest.Matchers.containsString("publisher"));
  }

  @Test
  public void aRootEventCarriesTheParentIdKeyOnTheWire() {
    // hasKey, not nullValue(): an absent JSON path reads as null too, and the difference is the
    // whole of what a consumer can rely on — the publisher that ships next probes for this key to
    // decide whether this service knows about causation. Asserted on the ARTIFACT because an
    // omit-nulls Jackson customizer or a dropped record component is exactly the class of change a
    // @QuarkusTest cannot distinguish from the right behaviour.
    String id =
        given()
            .contentType(ContentType.JSON)
            .body(
                "{\"name\":\"PackagedRoot\",\"occurredAt\":\"2026-07-31T09:00:00Z\",\"publisher\":\""
                    + PUBLISHER
                    + "\"}")
            .when()
            .post("/events/api/events")
            .then()
            .statusCode(200)
            .extract()
            .path("event.id");

    given()
        .when()
        .get("/events/api/events/" + id)
        .then()
        .statusCode(200)
        .body("event", org.hamcrest.Matchers.hasKey("parentId"))
        .body("event.parentId", org.hamcrest.Matchers.nullValue())
        // The tier key is pinned the same way, for the same probing consumer.
        .body("event", org.hamcrest.Matchers.hasKey("environment"))
        .body("event.environment", org.hamcrest.Matchers.nullValue())
        // ... and the publisher key, which a write now always fills.
        .body("event", org.hamcrest.Matchers.hasKey("publisher"))
        .body("event.publisher", org.hamcrest.Matchers.equalTo(PUBLISHER));
  }
}
