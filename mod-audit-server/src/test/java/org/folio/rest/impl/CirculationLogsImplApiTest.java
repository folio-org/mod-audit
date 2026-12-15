package org.folio.rest.impl;

import static io.restassured.RestAssured.given;
import static java.util.stream.Collectors.groupingBy;
import static org.awaitility.Awaitility.await;
import static org.folio.rest.jaxrs.model.LogRecord.Action.CREATED_THROUGH_OVERRIDE;
import static org.folio.util.Constants.NO_BARCODE;
import static org.folio.utils.TenantApiTestUtil.LOAN_ANONYMIZE_PAYLOAD_JSON;
import static org.folio.utils.TenantApiTestUtil.LOAN_AUTOMATIC_RENEWAL_FAILED_PAYLOAD_JSON;
import static org.folio.utils.TenantApiTestUtil.SAMPLES;
import static org.folio.utils.TenantApiTestUtil.getFile;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.TestSuite;
import org.folio.rest.jaxrs.model.LogRecord;
import org.folio.rest.jaxrs.model.LogRecord.Action;
import org.folio.rest.jaxrs.model.LogRecordCollection;
import org.folio.utils.KafkaTestProducerUtil;
import org.folio.utils.TenantApiTestUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class CirculationLogsImplApiTest extends ApiTestBase {

  // 3 of the 23 SAMPLES payloads (loan_wrong_action, loan_empty_action, anonymize_loan_closed) carry an
  // "action" value that LogRecord.Action doesn't recognize; LogRecordBuilder rejects them and no LogRecord
  // is ever persisted for them, so the 23 seeded payloads only ever yield 28 records.
  private static final int SAMPLE_LOG_RECORDS_TOTAL_AFTER_SEED = 28;
  // getCirculationAuditLogRecordsNoFilter() below expects one additional record: the anonymize test method
  // publishes LOAN_ANONYMIZE_PAYLOAD_JSON and (per JUnit's deterministic default method order) runs before
  // getCirculationAuditLogRecordsNoFilter, bringing the total seen by that assertion up to 29.
  private static final int SAMPLE_LOG_RECORDS_TOTAL = 29;

  private final Logger logger = LogManager.getLogger();

  @BeforeAll
  public static void prepareSampleData() {
    var payloads = SAMPLES.stream().map(TenantApiTestUtil::getFile).toList();
    KafkaTestProducerUtil.publishLogRecordEvents(TestSuite.getVertx(), TENANT.getValue(), payloads);

    awaitTotalRecords("", SAMPLE_LOG_RECORDS_TOTAL_AFTER_SEED);
  }

  private static void awaitTotalRecords(String query, int expectedTotalRecords) {
    await().atMost(Duration.ofSeconds(30))
      .untilAsserted(() -> given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + query)
        .then().statusCode(200)
        .assertThat().body("totalRecords", equalTo(expectedTotalRecords)));
  }

  @Test
  void getCirculationAuditLogRecordsNoFilter() {
    logger.info("Get circulation audit log records: no filter");
    given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT)
      .then().log().all().statusCode(200)
      .assertThat().body("totalRecords", equalTo(SAMPLE_LOG_RECORDS_TOTAL));
  }

  @Test
  void getCirculationAuditLogRecordsFilterByAction() {
    logger.info("Get circulation audit log records: filter by action");
    LogRecordCollection records = given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + "?query=action=Created")
      .then().log().all().statusCode(200).extract().body().as(LogRecordCollection.class);

    assertThat(records.getTotalRecords(), equalTo(3));
    assertThat(records.getLogRecords(), hasSize(3));

    Map<LogRecord.Object, List<LogRecord>> groupedByObjectRecords = records.getLogRecords().stream().collect(groupingBy(LogRecord::getObject));

    assertThat(groupedByObjectRecords.get(LogRecord.Object.MANUAL_BLOCK), hasSize(1));
    assertThat(groupedByObjectRecords.get(LogRecord.Object.MANUAL_BLOCK).get(0).getAction(), equalTo(Action.CREATED));

    assertThat(groupedByObjectRecords.get(LogRecord.Object.REQUEST), hasSize(2));
    Map<Action, List<LogRecord>> requestActions = groupedByObjectRecords.get(LogRecord.Object.REQUEST).stream().collect(groupingBy(LogRecord::getAction));

    assertThat(requestActions.get(Action.CREATED), notNullValue());
    assertThat(requestActions.get(CREATED_THROUGH_OVERRIDE), notNullValue());
  }

  @Test
  void getCirculationAuditLogRecordsFilterByUserBarcodeAndItemBarcode() {
    logger.info("Get circulation audit log records: filter by userBarcode and itemBarcode");
    given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + "?query=(userBarcode=40187925817754 AND items=326547658598)")
      .then().log().all().statusCode(200)
      .assertThat()
      .body("logRecords[0].object", anyOf(equalTo("Loan"), equalTo("Request")))
      .and().body("logRecords[1].object", anyOf(equalTo("Loan"), equalTo("Request")))
      .and()
      .body("totalRecords", equalTo(2));
  }

  @Test
  void anonymizeLoanShouldRemoveUserDataFromRelatedRecords() {
    logger.info("Anonymize loan: user data from related records should be removed");

    KafkaTestProducerUtil.publishLogRecordEvent(TestSuite.getVertx(), TENANT.getValue(), getFile(LOAN_ANONYMIZE_PAYLOAD_JSON));

    var query = "?query=(items=845687423)";
    awaitTotalRecords(query, 6);

    given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + query)
      .then().log().all().statusCode(200)
      .assertThat()
      .body("totalRecords", equalTo(6))
      .body("logRecords[0].userBarcode", is(NO_BARCODE))
      .and().body("logRecords[0].linkToIds.userId", is(emptyOrNullString()))
      .and().body("logRecords[1].userBarcode", is(NO_BARCODE))
      .and().body("logRecords[1].linkToIds.userId", is(emptyOrNullString()))
      .and().body("logRecords[2].userBarcode", is(NO_BARCODE))
      .and().body("logRecords[2].linkToIds.userId", is(emptyOrNullString()))
      .and().body("logRecords[3].userBarcode", is(NO_BARCODE))
      .and().body("logRecords[3].linkToIds.userId", is(emptyOrNullString()))
      .and().body("logRecords[4].userBarcode", is(NO_BARCODE))
      .and().body("logRecords[4].linkToIds.userId", is(emptyOrNullString()))
      .and().body("logRecords[5].userBarcode", is(NO_BARCODE))
      .and().body("logRecords[5].linkToIds.userId", is(emptyOrNullString()));
  }

  @Test
  void automaticRenewalFailedShouldBeRetrievableByActionQuery() {
    logger.info("Automatic renewal failed: event should be persisted and retrievable by action query");

    KafkaTestProducerUtil.publishLogRecordEvent(TestSuite.getVertx(), TENANT.getValue(),
      getFile(LOAN_AUTOMATIC_RENEWAL_FAILED_PAYLOAD_JSON));

    var isolatingQuery = "?query=(items=90001)";
    awaitTotalRecords(isolatingQuery, 1);

    given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + "?query=action==(\"Automatic renewal failed\")")
      .then().log().all().statusCode(200)
      .assertThat()
      .body("totalRecords", equalTo(1))
      .body("logRecords[0].action", equalTo("Automatic renewal failed"))
      .body("logRecords[0].description", equalTo("items cannot be renewed when there is an active recall request"))
      .body("logRecords[0].items[0].itemBarcode", equalTo("90001"))
      .body("logRecords[0].items[0].itemId", equalTo("100d10bf-2f06-4aa0-be15-0b95b2d9f9f4"))
      .body("logRecords[0].items[0].loanId", equalTo("336ec84c-27ed-483d-92e3-926fafa7ed2e"))
      .body("logRecords[0].userBarcode", equalTo("631888472578233"));
  }

  @Test
  void getFeeFineRelatedRecordOfVirtualItem() {
    // For virtual item, holdingsId and instanceId needs to be present, then only FE validation will work.
    // This record is already posted in beforeAll method so directly assert it using get endpoint with virtual item ID.
    given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + "?query=(items=100d10bf-2f06-4aa0-be15-0b95b2d9f9e4)")
      .then().log().all().statusCode(200)
      .assertThat()
      .body("totalRecords", equalTo(1))
      .body("logRecords[0].items[0].itemBarcode", is("virtualItem"))
      .and().body("logRecords[0].items[0].itemId", is("100d10bf-2f06-4aa0-be15-0b95b2d9f9e4"))
      .and().body("logRecords[0].items[0].instanceId", is("5bf370e0-8cca-4d9c-82e4-5170ab2a0a39"))
      .and().body("logRecords[0].items[0].holdingId", is("e3ff6133-b9a2-4d4c-a1c9-dc1867d4df19"));
  }

  @Test
  void getCirculationAuditLogRecordsMalformedQuery() {
    logger.info("get circulation audit log records: malformed query");
    given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + "?query=userbarcod=1000024158")
      .then().log().all().statusCode(200)
      .and().body("totalRecords", equalTo(0));
  }

  @Test
  void getCirculationAuditLogRecordsInvalidQuery() {
    logger.info("get circulation audit log records: invalid query");
    given().headers(headers()).get(CIRCULATION_LOGS_ENDPOINT + "?query=abcd")
      .then().log().all().statusCode(400);
  }

  @Test
  void getCirculationAuditLogRecordsForRequestCreatedThroughOverride() {
    verifyNumberOfLogRecordsWithAction(CREATED_THROUGH_OVERRIDE, 1);
  }

  private void verifyNumberOfLogRecordsWithAction(Action action, int expectedNumberOfRecords) {
    String query = String.format("action=\"%s\"", action.value());
    verifyNumberOfLogRecords(query, expectedNumberOfRecords);
  }

  private void verifyNumberOfLogRecords(String query, int expectedNumberOfRecords) {
    String url = String.format("%s?query=%s", CIRCULATION_LOGS_ENDPOINT, query);

    given().headers(headers())
      .get(url)
      .then()
      .log().all()
      .statusCode(200)
      .assertThat().body("totalRecords", equalTo(expectedNumberOfRecords));
  }

  @Test
  void getCirculationAuditLogRecordsWithDisabledIndexScan() {
    logger.info("Get circulation audit log records with disabled index scan");
    verifyNumberOfLogRecords("(items=9625254808725) sortby date/sort.descending", 3);
  }
}
