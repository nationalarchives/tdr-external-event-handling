package uk.gov.nationalarchives.externalevent

import org.scalatest.matchers.should.Matchers
import io.circe.parser.decode
import uk.gov.nationalarchives.externalevent.decoders._
import uk.gov.nationalarchives.externalevent.events._
import com.github.tomakehurst.wiremock.client.WireMock._
import com.amazonaws.services.lambda.runtime.LambdaLogger
import com.amazonaws.services.lambda.runtime.logging.LogLevel
import com.typesafe.config.ConfigFactory
import org.mockito.Mockito.never
import org.mockito.MockitoSugar.{mock, verify, when}
import org.mockito.ArgumentMatchers.{contains, eq => eqTo}

import java.util.UUID
import scala.jdk.CollectionConverters.ListHasAsScala
import TestUtils._

class DR2IntegrationSpec extends ExternalServicesSpec with Matchers {

  private val config = ConfigFactory.load()
  private val exportBucket = config.getString("s3.standardBucket")
  private val dirtyBucket = config.getString("s3.dirtyBucket")
  private val cleanBucket = config.getString("s3.cleanBucket")
  private val quarantineBucket = config.getString("s3.quarantineBucket")
  private val consignmentTag = config.getString("tags.consignmentId")
  private val userTag = config.getString("tags.userId")
  private val sourceTag = config.getString("tags.assetSource")
  private val matchIdTag = config.getString("tags.uploadMatchId")
  private val consignmentId = UUID.randomUUID().toString
  private val userId = UUID.randomUUID().toString
  private val contextTags = Map(consignmentTag -> consignmentId, userTag -> userId)

  "Lambda" should "correctly handle a single DR2 message" in {
    mockS3ListResponse(prefix = prefixUUID, files = List(file1UUID, file2UUID, file3UUID))
    mockS3GetTaggingResponse()
    mockS3PutResponse()
    authOk()
    graphqlOkJson()

    new Lambda().handleRequest(getSQSEvent(List(standardDR2Message)), mockContext)

    wiremockS3.verify(
      putRequestedFor(urlMatching(".*\\?tagging"))
        .withRequestBody(equalToXml(expectedPutTagsRequestXml))
    )
    wiremockS3.verify(
      4,
      putRequestedFor(urlMatching(".*\\?tagging"))
    )
  }

  "Lambda" should "correctly handle multiple DR2 messages" in {
    mockS3ListResponse(prefix = prefixUUID, files = List(file1UUID, file2UUID, file3UUID))
    mockS3GetTaggingResponse()
    mockS3PutResponse()
    authOk()
    graphqlOkJson()

    new Lambda().handleRequest(getSQSEvent(List(standardDR2Message, nonStandardDR2Message)), mockContext)

    wiremockS3.verify(
      putRequestedFor(urlMatching(".*\\?tagging"))
        .withRequestBody(equalToXml(expectedPutTagsRequestXml))
    )
    wiremockS3.verify(
      8,
      putRequestedFor(urlMatching(".*\\?tagging"))
    )
  }

  "DR2EventHandler" should "apply tags to all files at location including metadata file on receipt of a standard DR2 message" in {
    val files = List(file1UUID, file2UUID, file3UUID)
    mockS3ListResponse(prefix = prefixUUID, files = List(file1UUID, file2UUID, file3UUID))
    mockS3GetTaggingResponse()
    mockS3PutResponse()
    authOk()
    graphqlOkJson()
    val ev = runEventHandler(standardDR2Message)

    wiremockS3.verify(
      putRequestedFor(urlMatching(s"/${ev.assetId}.metadata\\?tagging"))
        .withRequestBody(equalToXml(expectedPutTagsRequestXml))
    )

    files.foreach { file =>
      wiremockS3.verify(
        putRequestedFor(urlMatching(s"/${ev.assetId}/$file\\?tagging"))
          .withRequestBody(equalToXml(expectedPutTagsRequestXml))
      )
    }
  }

  "DR2EventHandler" should "apply tags to all files at location including metadata file on receipt of a non-standard DR2 message" in {
    val files = List(file1UUID, file2UUID, file3UUID)
    mockS3ListResponse(prefix = prefixUUID, files = List(file1UUID, file2UUID, file3UUID))
    mockS3GetTaggingResponse()
    mockS3PutResponse()
    authOk()
    graphqlOkJson()
    val ev = runEventHandler(nonStandardDR2Message)

    wiremockS3.verify(
      putRequestedFor(urlMatching(s"/${ev.assetId}.metadata\\?tagging"))
        .withRequestBody(equalToXml(expectedPutTagsRequestXml))
    )

    files.foreach { file =>
      wiremockS3.verify(
        putRequestedFor(urlMatching(s"/${ev.assetId}/$file\\?tagging"))
          .withRequestBody(equalToXml(expectedPutTagsRequestXml))
      )
    }
  }

  "DR2EventHandler" should "warn and perform no external work for an unsupported message type" in {
    val logger = mock[LambdaLogger]

    val ev = runEventHandler(incorrectDR2MessageType, updateFileStatus = true, logger = logger)

    wiremockS3.getAllServeEvents.asScala should be(empty)
    wiremockGraphql.getAllServeEvents.asScala should be(empty)
    wiremockAuth.getAllServeEvents.asScala should be(empty)
    wiremockSsm.getAllServeEvents.asScala should be(empty)
    verify(logger).log(contains(s"unsupported DR2 message type ${ev.messageType} for asset ${ev.assetId}"), eqTo(LogLevel.WARN))
  }

  "DR2EventHandler" should "send file status updates to the API for asset" in {
    val fileIds = List(file1UUID, file2UUID, file3UUID)
    mockS3ListResponse(prefix = prefixUUID, files = fileIds)
    mockS3GetTaggingResponse()
    mockS3PutResponse()
    authOk()
    graphqlOkJson()
    runEventHandler(standardDR2Message, true)

    val serveEvents = wiremockGraphql.getAllServeEvents.asScala
    val fileStatusUpdates = serveEvents.filter(_.getRequest.getBodyAsString.contains("addMultipleFileStatuses"))
    fileStatusUpdates.size should be(fileIds.size)
  }

  for (source <- List(None, Some("SharePoint"))) {
    "DR2EventHandler" should s"tag upstream record copies and preserve their tags with asset source $source" in {
      val files = List(file1UUID, file2UUID)
      val exportTags = contextTags ++ source.map(sourceTag -> _)
      val matchIds = files.map(file => file -> UUID.randomUUID().toString).toMap
      mockS3ListResponse(prefixUUID, files)
      mockS3GetTaggingResponse(Map("ExistingTag" -> "existing-value"))
      mockS3GetTaggingResponse(exportTags, Some(exportBucket))
      files.foreach { file =>
        val recordTags = exportTags ++ source.map(_ => matchIdTag -> matchIds(file))
        val tagSet = recordTags.map { case (key, value) => s"<Tag><Key>$key</Key><Value>$value</Value></Tag>" }.mkString
        wiremockS3.stubFor(
          get(urlEqualTo(s"/$prefixUUID/$file?tagging"))
            .withHeader("Host", equalTo(s"$exportBucket.localhost:8003"))
            .willReturn(ok(s"<Tagging><TagSet>$tagSet</TagSet></Tagging>").withHeader("Content-Type", "application/xml"))
        )
      }
      mockS3PutResponse()
      authOk()
      graphqlOkJson()

      runEventHandler(standardDR2Message, updateFileStatus = true)

      files.foreach { file =>
        val dirtyKeys = source match {
          case Some(value) =>
            List(
              s"$userId/$value/$consignmentId/records/${matchIds(file)}",
              s"$userId/$value/$consignmentId/metadata/${matchIds(file)}.metadata"
            )
          case None => List(s"$userId/$consignmentId/$file")
        }
        val targets = dirtyKeys.map(dirtyBucket -> _) ++ List(cleanBucket -> s"$consignmentId/$file", quarantineBucket -> s"$consignmentId/$file")
        targets.foreach {
          case (bucket, key) =>
            wiremockS3.verify(
              1,
              putRequestedFor(urlEqualTo(s"/$key?tagging"))
                .withHeader("Host", equalTo(s"$bucket.localhost:8003"))
                .withRequestBody(matchingXPath(tagWithValue("PreserveDigitalAssetIngest", "Complete")))
                .withRequestBody(matchingXPath(tagWithValue("ExistingTag", "existing-value")))
                .withRequestBody(notMatching(".*TestConsignmentId.*"))
            )
        }
        wiremockS3.verify(
          putRequestedFor(urlEqualTo(s"/$prefixUUID/$file?tagging"))
            .withHeader("Host", equalTo(s"$exportBucket.localhost:8003"))
            .withRequestBody(matchingXPath(tagWithValue("PreserveDigitalAssetIngest", "Complete")))
            .withRequestBody(matchingXPath(tagWithValue(consignmentTag, consignmentId)))
            .withRequestBody(matchingXPath(tagWithValue(userTag, userId)))
        )
      }
      wiremockS3.verify(if (source.isDefined) 11 else 9, putRequestedFor(urlMatching(".*\\?tagging")))
      wiremockS3.verify(
        putRequestedFor(urlEqualTo(s"/$prefixUUID.metadata?tagging"))
          .withHeader("Host", equalTo(s"$exportBucket.localhost:8003"))
          .withRequestBody(matchingXPath(tagWithValue(consignmentTag, consignmentId)))
          .withRequestBody(matchingXPath(tagWithValue(userTag, userId)))
      )
      val fileStatusUpdates = wiremockGraphql.getAllServeEvents.asScala.filter(_.getRequest.getBodyAsString.contains("addMultipleFileStatuses"))
      fileStatusUpdates.size should be(files.size)
    }
  }

  for (matchId <- List(None, Some(""))) {
    "DR2EventHandler" should s"skip only SharePoint dirty objects when UploadMatchId is $matchId" in {
      val logger = mock[LambdaLogger]
      mockS3ListResponse(prefixUUID, List(file1UUID))
      mockS3GetTaggingResponse()
      mockS3GetTaggingResponse(contextTags ++ Map(sourceTag -> "SharePoint") ++ matchId.map(matchIdTag -> _), Some(exportBucket))
      mockS3PutResponse()
      authOk()
      graphqlOkJson()

      runEventHandler(standardDR2Message, updateFileStatus = true, logger = logger)

      wiremockS3.verify(0, putRequestedFor(urlMatching(".*\\?tagging")).withHeader("Host", equalTo(s"$dirtyBucket.localhost:8003")))
      List(cleanBucket, quarantineBucket).foreach { bucket =>
        wiremockS3.verify(
          1,
          putRequestedFor(urlEqualTo(s"/$consignmentId/$file1UUID?tagging"))
            .withHeader("Host", equalTo(s"$bucket.localhost:8003"))
        )
      }
      wiremockS3.verify(4, putRequestedFor(urlMatching(".*\\?tagging")))
      verify(logger).log(contains(s"missing $matchIdTag"), eqTo(LogLevel.WARN))
      wiremockGraphql.getAllServeEvents.asScala.count(_.getRequest.getBodyAsString.contains("addMultipleFileStatuses")) should be(1)
    }
  }

  for (missingContext <- List(Map.empty[String, String], Map(consignmentTag -> consignmentId), Map(userTag -> userId), contextTags.updated(userTag, ""))) {
    "DR2EventHandler" should s"keep tagging exports but warn and skip upstream copies when context is incomplete: $missingContext" in {
      val logger = mock[LambdaLogger]
      mockS3ListResponse(prefixUUID, List(file1UUID))
      mockS3GetTaggingResponse(missingContext)
      mockS3PutResponse()

      runEventHandler(standardDR2Message, logger = logger)

      wiremockS3.verify(2, putRequestedFor(urlMatching(".*\\?tagging")).withHeader("Host", equalTo(s"$exportBucket.localhost:8003")))
      wiremockS3.verify(2, putRequestedFor(urlMatching(".*\\?tagging")))
      verify(logger).log(contains("missing"), eqTo(LogLevel.WARN))
    }
  }

  "Lambda" should "continue processing ingest-complete messages after an unsupported DR2 message" in {
    mockS3ListResponse(prefixUUID, List(file1UUID))
    mockS3GetTaggingResponse()
    mockS3PutResponse()
    authOk()
    graphqlOkJson()

    new Lambda().handleRequest(getSQSEvent(List(incorrectDR2MessageType, standardDR2Message)), mockContext)

    wiremockS3.verify(2, putRequestedFor(urlMatching(".*\\?tagging")).withHeader("Host", equalTo(s"$exportBucket.localhost:8003")))
    wiremockS3.verify(2, putRequestedFor(urlMatching(".*\\?tagging")))
    wiremockGraphql.getAllServeEvents.asScala.count(_.getRequest.getBodyAsString.contains("addMultipleFileStatuses")) should be(1)
  }

  "Lambda" should "log malformed messages with their IDs and continue processing the batch" in {
    val logger = mock[LambdaLogger]
    val context = mockContext
    when(context.getLogger).thenReturn(logger)
    val event = getSQSEvent(List(notJSON, standardDR2Message))
    event.getRecords.get(0).setMessageId("malformed-message")
    mockS3ListResponse(prefixUUID, List(file1UUID))
    mockS3GetTaggingResponse()
    mockS3PutResponse()
    authOk()
    graphqlOkJson()

    new Lambda().handleRequest(event, context)

    verify(logger).log(contains("Failed to decode SQS message malformed-message:"), eqTo(LogLevel.ERROR))
    wiremockS3.verify(2, putRequestedFor(urlMatching(".*\\?tagging")))
    wiremockGraphql.getAllServeEvents.asScala.count(_.getRequest.getBodyAsString.contains("addMultipleFileStatuses")) should be(1)
  }

  for (operation <- List("GET", "PUT")) {
    "DR2EventHandler" should s"skip record follow-up work when export tagging fails during $operation" in {
      val logger = mock[LambdaLogger]
      mockS3ListResponse(prefixUUID, List(file1UUID))
      mockS3GetTaggingResponse(contextTags)
      mockS3PutResponse()
      wiremockS3.stubFor(
        request(operation, urlEqualTo(s"/$prefixUUID/$file1UUID?tagging"))
          .withHeader("Host", equalTo(s"$exportBucket.localhost:8003"))
          .willReturn(aResponse().withStatus(403).withHeader("Content-Type", "application/xml").withBody("<Error><Code>AccessDenied</Code></Error>"))
      )

      runEventHandler(standardDR2Message, updateFileStatus = true, logger = logger)

      List(dirtyBucket, cleanBucket, quarantineBucket).foreach { bucket =>
        wiremockS3.verify(0, putRequestedFor(urlMatching(".*\\?tagging")).withHeader("Host", equalTo(s"$bucket.localhost:8003")))
      }
      wiremockGraphql.getAllServeEvents.asScala should be(empty)
      wiremockS3.verify(1, putRequestedFor(urlEqualTo(s"/$prefixUUID.metadata?tagging")))
      verify(logger).log(contains(s"Error adding tags to s3://$exportBucket/$prefixUUID/$file1UUID"), eqTo(LogLevel.ERROR))
    }
  }

  for (
    (status, code, isMissing) <- List((404, "NoSuchKey", true), (403, "AccessDenied", false), (404, "NoSuchBucket", false));
    operation <- List("GET", "PUT")
  ) {
    "DR2EventHandler" should s"handle quarantine $code from $operation without affecting other copies" in {
      val logger = mock[LambdaLogger]
      mockS3ListResponse(prefixUUID, List(file1UUID))
      mockS3GetTaggingResponse()
      mockS3GetTaggingResponse(contextTags, Some(exportBucket))
      mockS3PutResponse()
      wiremockS3.stubFor(
        request(operation, urlMatching(".*\\?tagging"))
          .withHeader("Host", equalTo(s"$quarantineBucket.localhost:8003"))
          .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/xml").withBody(s"<Error><Code>$code</Code></Error>"))
      )

      runEventHandler(standardDR2Message, logger = logger)

      List(dirtyBucket -> s"$userId/$consignmentId/$file1UUID", cleanBucket -> s"$consignmentId/$file1UUID").foreach {
        case (bucket, key) =>
          wiremockS3.verify(
            putRequestedFor(urlEqualTo(s"/$key?tagging")).withHeader("Host", equalTo(s"$bucket.localhost:8003"))
          )
      }
      val quarantineLocation = s"s3://$quarantineBucket/$consignmentId/$file1UUID"
      verify(logger, never()).log(contains(quarantineLocation), eqTo(LogLevel.WARN))
      if (isMissing) verify(logger, never()).log(contains(quarantineLocation), eqTo(LogLevel.ERROR))
      else verify(logger).log(contains(quarantineLocation), eqTo(LogLevel.ERROR))
    }
  }

  for (
    (status, code, level) <- List((404, "NoSuchKey", LogLevel.WARN), (403, "AccessDenied", LogLevel.ERROR), (404, "NoSuchBucket", LogLevel.ERROR));
    operation <- List("GET", "PUT")
  ) {
    "DR2EventHandler" should s"log $code from $operation and continue tagging the other upstream copies" in {
      val logger = mock[LambdaLogger]
      mockS3ListResponse(prefixUUID, List(file1UUID))
      mockS3GetTaggingResponse()
      mockS3GetTaggingResponse(contextTags, Some(exportBucket))
      mockS3PutResponse()
      wiremockS3.stubFor(
        request(operation, urlMatching(".*\\?tagging"))
          .withHeader("Host", equalTo(s"$dirtyBucket.localhost:8003"))
          .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/xml").withBody(s"<Error><Code>$code</Code></Error>"))
      )

      runEventHandler(standardDR2Message, logger = logger)

      List(cleanBucket, quarantineBucket).foreach { bucket =>
        wiremockS3.verify(
          putRequestedFor(urlEqualTo(s"/$consignmentId/$file1UUID?tagging"))
            .withHeader("Host", equalTo(s"$bucket.localhost:8003"))
        )
      }
      wiremockS3.verify(
        if (operation == "PUT") 1 else 0,
        putRequestedFor(urlMatching(".*\\?tagging")).withHeader("Host", equalTo(s"$dirtyBucket.localhost:8003"))
      )
      verify(logger).log(contains(s"s3://$dirtyBucket/"), eqTo(level))
    }
  }

  private def tagWithValue(key: String, value: String): String =
    s"//*[local-name()='Tag'][*[local-name()='Key']='$key' and *[local-name()='Value']='$value']"

  def runEventHandler(eventType: String, updateFileStatus: Boolean = false, logger: LambdaLogger = mockContext.getLogger): DR2EventDecoder.DR2Event = {
    val ev = decode[DR2EventDecoder.DR2Event](sqsMessage(eventType).getBody)
      .getOrElse(throw new RuntimeException(s"Failed to decode DR2 Event of type: $eventType"))

    DR2EventHandler.handleEvent(ev, updateFileStatus)(logger)
    ev
  }
}
