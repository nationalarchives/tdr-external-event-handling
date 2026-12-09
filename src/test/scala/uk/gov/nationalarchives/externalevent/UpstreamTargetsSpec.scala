package uk.gov.nationalarchives.externalevent

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import uk.gov.nationalarchives.externalevent.events.UpstreamTargets
import uk.gov.nationalarchives.externalevent.events.UpstreamTargets._

class UpstreamTargetsSpec extends AnyFlatSpec with Matchers {
  private val names = ContextTagNames("consignment-tag", "user-tag", "source-tag", "match-tag")
  private val buckets = Buckets("dirty", "clean", "quarantine")
  private val requiredTags = Map(names.consignmentId -> "consignment", names.userId -> "user")

  "UpstreamTargets" should "use the file ID for ordinary dirty uploads even when a numeric match ID exists" in {
    val context = UpstreamTargets.contextFromTags(requiredTags ++ Map(names.assetSource -> "", names.uploadMatchId -> "1"), names).toOption.get

    UpstreamTargets.build(context, "file", buckets) should be(
      TargetPlan(
        List(TagTarget("dirty", "user/consignment/file"), TagTarget("clean", "consignment/file"), TagTarget("quarantine", "consignment/file")),
        missingUploadMatchId = false
      )
    )
  }

  it should "use the upload match ID for both SharePoint dirty objects and the file ID elsewhere" in {
    val context = UpstreamTargets.contextFromTags(requiredTags ++ Map(names.assetSource -> "SharePoint", names.uploadMatchId -> "upload-match"), names).toOption.get

    UpstreamTargets.build(context, "file", buckets) should be(
      TargetPlan(
        List(
          TagTarget("dirty", "user/SharePoint/consignment/metadata/upload-match.metadata"),
          TagTarget("dirty", "user/SharePoint/consignment/records/upload-match"),
          TagTarget("clean", "consignment/file"),
          TagTarget("quarantine", "consignment/file")
        ),
        missingUploadMatchId = false
      )
    )
  }

  for (matchId <- List(None, Some(""))) {
    it should s"keep clean and quarantine targets when the SharePoint match ID is $matchId" in {
      val tags = requiredTags ++ Map(names.assetSource -> "SharePoint") ++ matchId.map(names.uploadMatchId -> _)
      val context = UpstreamTargets.contextFromTags(tags, names).toOption.get

      UpstreamTargets.build(context, "file", buckets) should be(
        TargetPlan(List(TagTarget("clean", "consignment/file"), TagTarget("quarantine", "consignment/file")), missingUploadMatchId = true)
      )
    }
  }

  for (
    tagName <- List(names.consignmentId, names.userId);
    tags <- List(requiredTags - tagName, requiredTags.updated(tagName, ""))
  ) {
    it should s"reject missing or empty required context: $tags" in {
      UpstreamTargets.contextFromTags(tags, names) should be(Left(s"missing ${names.consignmentId} or ${names.userId} tag"))
    }
  }
}
