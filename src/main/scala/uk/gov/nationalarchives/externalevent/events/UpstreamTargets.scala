package uk.gov.nationalarchives.externalevent.events

object UpstreamTargets {
  case class ContextTagNames(consignmentId: String, userId: String, assetSource: String, uploadMatchId: String)
  case class Buckets(dirty: String, clean: String, quarantine: String)
  case class ExportContext(consignmentId: String, userId: String, assetSource: Option[String], uploadMatchId: Option[String])
  case class TagTarget(bucket: String, key: String)
  case class TargetPlan(targets: List[TagTarget], missingUploadMatchId: Boolean)

  def contextFromTags(tags: Map[String, String], names: ContextTagNames): Either[String, ExportContext] = {
    def value(name: String): Option[String] = tags.get(name).filter(_.nonEmpty)

    (value(names.consignmentId), value(names.userId)) match {
      case (Some(consignment), Some(user)) =>
        Right(ExportContext(consignment, user, value(names.assetSource), value(names.uploadMatchId)))
      case _ => Left(s"missing ${names.consignmentId} or ${names.userId} tag")
    }
  }

  def build(context: ExportContext, fileId: String, buckets: Buckets): TargetPlan = {
    val ExportContext(consignment, user, source, matchId) = context
    val dirtyKeys = (source, matchId) match {
      case (None, _) => List(s"$user/$consignment/$fileId")
      case (Some(assetSource), Some(uploadMatchId)) =>
        List(
          s"$user/$consignment/$assetSource/metadata/$uploadMatchId.metadata",
          s"$user/$consignment/$assetSource/record/$uploadMatchId"
        )
      case (Some(_), None) => Nil
    }
    val targets = dirtyKeys.map(TagTarget(buckets.dirty, _)) ++ List(
      TagTarget(buckets.clean, s"$consignment/$fileId"),
      TagTarget(buckets.quarantine, s"$consignment/$fileId")
    )
    TargetPlan(targets, missingUploadMatchId = source.isDefined && matchId.isEmpty)
  }
}
