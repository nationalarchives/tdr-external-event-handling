package uk.gov.nationalarchives.externalevent.decoders

import io.circe.{Decoder, HCursor}

object DR2EventDecoder {
  val IngestCompleteMessageType = "preserve.digital.asset.ingest.complete"

  sealed trait DR2Event extends IncomingEvent {
    def messageType: String
    def assetId: String
  }

  case class IngestComplete(assetId: String) extends DR2Event {
    override val messageType: String = IngestCompleteMessageType
  }

  case class UnsupportedDR2Message(messageType: String, assetId: String) extends DR2Event

  implicit val decodeDR2Event: Decoder[DR2Event] = new Decoder[DR2Event] {
    final def apply(c: HCursor): Decoder.Result[DR2Event] = {
      for {
        messageType <- c.downField("properties").downField("messageType").as[String]
        assetId <- c.downField("parameters").downField("assetId").as[String]
      } yield {
        messageType match {
          case IngestCompleteMessageType => IngestComplete(assetId)
          case other                     => UnsupportedDR2Message(other, assetId)
        }
      }
    }
  }
}
