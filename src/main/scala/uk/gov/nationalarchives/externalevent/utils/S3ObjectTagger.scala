package uk.gov.nationalarchives.externalevent.utils

import cats.effect.unsafe.implicits.global
import com.amazonaws.services.lambda.runtime.LambdaLogger
import com.amazonaws.services.lambda.runtime.logging.LogLevel
import software.amazon.awssdk.services.s3.model.S3Exception
import uk.gov.nationalarchives.aws.utils.s3.S3Utils

import java.util.concurrent.{CompletionException, ExecutionException}
import scala.annotation.tailrec
import scala.util.{Failure, Success, Try}

object S3ObjectTagger {
  sealed trait MissingObjectPolicy

  object MissingObjectPolicy {
    case object WarnAndSkip extends MissingObjectPolicy
    case object LogError extends MissingObjectPolicy
    case object SkipSilently extends MissingObjectPolicy
  }
}

class S3ObjectTagger(s3Utils: S3Utils) {
  import S3ObjectTagger.MissingObjectPolicy

  def addTags(bucket: String, key: String, tags: Map[String, String], missingObjectPolicy: MissingObjectPolicy)(implicit logger: LambdaLogger): Boolean = {
    Try(s3Utils.addObjectTags(bucket, key, tags).unsafeRunSync()) match {
      case Success(_) =>
        logger.log(s"Tags added successfully to s3://$bucket/$key", LogLevel.INFO)
        true
      case Failure(error) =>
        underlyingError(error) match {
          case e: S3Exception if missingObjectPolicy == MissingObjectPolicy.WarnAndSkip && e.statusCode() == 404 && Option(e.awsErrorDetails()).exists(_.errorCode() == "NoSuchKey") =>
            logger.log(s"Skipping missing upstream object s3://$bucket/$key", LogLevel.WARN)
          case e: S3Exception if missingObjectPolicy == MissingObjectPolicy.SkipSilently && e.statusCode() == 404 && Option(e.awsErrorDetails()).exists(_.errorCode() == "NoSuchKey") =>
            ()
          case e =>
            logger.log(s"Error adding tags to s3://$bucket/$key: ${e.getMessage}", LogLevel.ERROR)
        }
        false
    }
  }

  @tailrec
  private def underlyingError(error: Throwable): Throwable = error match {
    case e: ExecutionException if e.getCause != null  => underlyingError(e.getCause)
    case e: CompletionException if e.getCause != null => underlyingError(e.getCause)
    case e                                           => e
  }
}
