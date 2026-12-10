package uk.gov.nationalarchives.externalevent.events

import com.amazonaws.services.lambda.runtime.LambdaLogger
import com.amazonaws.services.lambda.runtime.logging.LogLevel
import com.typesafe.config.{Config, ConfigFactory}
import graphql.codegen.AddMultipleFileStatuses.{addMultipleFileStatuses => amfs}
import uk.gov.nationalarchives.aws.utils.s3.{S3Clients, S3Utils}
import uk.gov.nationalarchives.externalevent.GraphQlApi
import uk.gov.nationalarchives.externalevent.decoders.DR2EventDecoder.{DR2Event, IngestComplete, UnsupportedDR2Message}
import uk.gov.nationalarchives.externalevent.events.UpstreamTargets.{Buckets, ContextTagNames}
import uk.gov.nationalarchives.externalevent.utils.S3ObjectTagger
import uk.gov.nationalarchives.externalevent.utils.S3ObjectTagger.MissingObjectPolicy
import uk.gov.nationalarchives.tdr.common.utils.objectkeycontext.Context
import uk.gov.nationalarchives.tdr.common.utils.objectkeycontext.ObjectTypes.Record

import scala.concurrent.ExecutionContext
import scala.util.Try

object DR2EventHandler {

  private val config: Config = ConfigFactory.load()
  private val bucket = config.getString("s3.standardBucket")
  private val s3Utils = S3Utils(S3Clients.s3Async(config.getString("s3.endpoint")))
  private val objectTagger = new S3ObjectTagger(s3Utils)
  private val ingestKey = config.getString("tags.dr2IngestKey")
  private val ingestValue = config.getString("tags.dr2IngestValue")
  private val ingestTags = Map(ingestKey -> ingestValue)
  private val contextTagNames = ContextTagNames(
    config.getString("tags.consignmentId"),
    config.getString("tags.userId"),
    config.getString("tags.assetSource"),
    config.getString("tags.uploadMatchId")
  )
  private val upstreamBuckets = Buckets(config.getString("s3.dirtyBucket"), config.getString("s3.cleanBucket"), config.getString("s3.quarantineBucket"))

  def handleEvent(ev: DR2Event, doUpdate: Boolean = config.getBoolean("allowFileStatusUpdate"))(implicit logger: LambdaLogger): Unit = {
    ev match {
      case event: IngestComplete => handleIngestComplete(event, doUpdate)
      case UnsupportedDR2Message(messageType, assetId) =>
        logger.log(s"Ignoring unsupported DR2 message type $messageType for asset $assetId", LogLevel.WARN)
    }
  }

  private def handleIngestComplete(ev: IngestComplete, doUpdate: Boolean)(implicit logger: LambdaLogger): Unit = {
    s3Utils.listAllObjectsWithPrefix(bucket, ev.assetId).map(_.key).foreach { key =>
      val objectContext = Context.objectKeyParser(key, bucket)
      Try {
        if (objectTagger.addTags(bucket, key, ingestTags, MissingObjectPolicy.LogError)) {
          if (objectContext.objectType.contains(Record)) {
            val fileId = objectContext.fileId.getOrElse(throw new IllegalArgumentException(s"Missing file ID in export record key $key")).toString
            tagUpstreamObjects(key, fileId)
            updateFileStatus(fileId, ingestKey, ingestValue, doUpdate)
          }
        }
      }.recover { case e: Exception =>
        logger.log(s"Error processing export object s3://$bucket/$key: ${e.getMessage}", LogLevel.ERROR)
      }
    }
  }

  private def tagUpstreamObjects(exportKey: String, fileId: String)(implicit logger: LambdaLogger): Unit = {
    Try {
      val contextTags = s3Utils.getObjectTags(bucket, exportKey)
      UpstreamTargets.contextFromTags(contextTags, contextTagNames) match {
        case Right(context) =>
          val plan = UpstreamTargets.build(context, fileId, upstreamBuckets)
          if (plan.missingUploadMatchId) {
            logger.log(s"Skipping dirty bucket tagging for $exportKey: missing ${contextTagNames.uploadMatchId} tag", LogLevel.WARN)
          }
          plan.targets.foreach { target =>
            val policy =
              if (target.bucket == upstreamBuckets.quarantine) MissingObjectPolicy.SkipSilently
              else MissingObjectPolicy.WarnAndSkip
            objectTagger.addTags(target.bucket, target.key, ingestTags, policy)
          }
        case Left(reason) =>
          logger.log(s"Skipping upstream tagging for $exportKey: $reason", LogLevel.WARN)
      }
    }.recover { case e: Exception =>
      logger.log(s"Error reading contextual tags for $exportKey: ${e.getMessage}", LogLevel.ERROR)
    }
  }

  private def updateFileStatus(assetId: String, statusType: String, statusValue: String, doUpdate: Boolean)(implicit logger: LambdaLogger): amfs.Data = {
    if (doUpdate) {
      implicit val ec: ExecutionContext = ExecutionContext.global
      logger.log(s"Updating file status for asset $assetId with type $statusType and value $statusValue", LogLevel.INFO)
      val graphQlApi: GraphQlApi = GraphQlApi(config)(logger)
      val resp = graphQlApi.updateFileStatus(assetId, statusType, statusValue)
      resp
    } else amfs.Data(List.empty)
  }
}
