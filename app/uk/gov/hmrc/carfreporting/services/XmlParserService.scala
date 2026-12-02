/*
 * Copyright 2026 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.carfreporting.services

import org.codehaus.stax2.validation.*
import play.api.{Environment, Logging}
import uk.gov.hmrc.carfreporting.connectors.FtsConnector
import uk.gov.hmrc.carfreporting.dispatchers.XmlDispatcher
import uk.gov.hmrc.carfreporting.models.*
import uk.gov.hmrc.carfreporting.models.ValidationType.{BusinessRules, CARF}
import uk.gov.hmrc.carfreporting.models.errors.*
import uk.gov.hmrc.carfreporting.models.submission.FileStatus
import uk.gov.hmrc.carfreporting.repositories.SubmissionRepository
import uk.gov.hmrc.carfreporting.types.ResultT

import java.io.{BufferedInputStream, ByteArrayInputStream, FileNotFoundException, InputStream}
import java.net.{URI, URL}
import java.nio.charset.StandardCharsets.UTF_8
import javax.inject.{Inject, Singleton}
import scala.concurrent.Future
import scala.util.{Failure, Success, Try, Using}

@Singleton
class XmlParserService @Inject (
    dataHandlerService: XmlDataHandlerService,
    submissionRepository: SubmissionRepository,
    ftsConnector: FtsConnector
)(env: Environment)(implicit xmlDispatcher: XmlDispatcher)
    extends Logging {

  def validateAndExtractCarf(path: String): ResultT[ExtractedCarfFileDetails] =
    for {
      schema      <- loadSchema(CARF)
      inputStream <-
        openInputStreamCarf(
          path
        )
      result      <- initiate(schema, inputStream) { (schema, inputStream) =>
                       dataHandlerService.carfValidationAndExtraction(schema, inputStream)
                     }
    } yield result

  def validateAndExtractBusinessRules(
      path: String,
      correlationId: String
  ): ResultT[ExtractedBusinessRulesFileDetails] =
    for {
      schema               <- loadSchema(BusinessRules)
      inputStream          <- openInputStream(path, correlationId).leftFlatMap(logParsingError(_, correlationId))
      extractedFileDetails <-
        initiate(schema, inputStream) { (schema, inputStream) =>
          dataHandlerService.businessRulesValidationAndExtraction(schema, inputStream)
        }.leftFlatMap(logParsingError(_, correlationId))
      _                    <- {
        val uploadIdFromFile = extractedFileDetails.uploadId
        extractedFileDetails.validationResult.status match {
          case ValidationStatus.Accepted =>
            submissionRepository.updateStatus(
              uploadIdFromFile,
              FileStatus.Accepted
            )
          case ValidationStatus.Rejected =>
            submissionRepository.updateStatusWithErrors(
              uploadIdFromFile,
              FileStatus.Rejected,
              extractedFileDetails.validationErrors
            )
        }
      }
    } yield extractedFileDetails

  private def logParsingError[T](initialError: CarfError, correlationId: String): ResultT[T] = {
    logger.warn(
      s"[XmlParserService][logParsingError] XML Parsing Failure detected. < Error: $initialError, correlationId: $correlationId >"
    )
    ResultT.fromError(initialError)
  }

  private def initiate[A](schema: XMLValidationSchema, inputStream: InputStream)(
      f: (schema: XMLValidationSchema, inputStream: InputStream) => Either[CarfError, A]
  ): ResultT[A] =
    ResultT.fromFuture {
      Future {
        f(schema, inputStream)
      } andThen { _ =>
        inputStream.close()
      } recover { e =>
        inputStream.close()
        logger.warn(s"[XmlParserService][initiate] Fatal Error XML Stream Failed with message: ${e.getMessage}")
        Left(InternalServerError(e.getMessage))
      }
    }

  protected def openStream(url: URL): InputStream = url.openStream()

  private def openInputStreamCarf(path: String): ResultT[InputStream] =
    Try {
      Try(new URI(path).toURL).toOption
        .orElse(env.resource(path))
        .map { url =>
          new java.io.BufferedInputStream(openStream(url))
        }
    } match {
      case Success(Some(in))                                 => ResultT.fromValue(in)
      case Success(None) | Failure(_: FileNotFoundException) =>
        logger.error("[XmlParserService][openInputStream] XML file cannot be found with path provided")
        ResultT.fromError(InternalServerError("XML file cannot be found with path provided"))
      case Failure(e)                                        =>
        logger.error(
          s"[XmlParserService][openInputStream] Unexpected error when creating Buffered Input Stream: ${e.getMessage}"
        )
        ResultT.fromError(
          InternalServerError(s"Unexpected error when creating Buffered Input Stream: ${e.getMessage}")
        )
    }

  private def openInputStream(path: String, correlationId: String): ResultT[InputStream] =
    val raw = remoteUrl(path) match
      case Some(url) => ftsConnector.downloadBusinessRulesFile(url)
      case None      => openLocal(path, correlationId)
    raw.map(new BufferedInputStream(_))

  // Only http(s) goes over the network. Other file paths (e.g: file:, jar: and classpath) stay local
  private def remoteUrl(path: String): Option[URL] =
    Try(new URI(path)).toOption
      .filter(uri => Option(uri.getScheme).exists(s => s.equalsIgnoreCase("http") || s.equalsIgnoreCase("https")))
      .flatMap(uri => Try(uri.toURL).toOption)

  private def openLocal(path: String, correlationId: String): ResultT[InputStream] =
    env.resource(path) match
      case None      => ResultT.fromError(InternalServerError("Could not find file"))
      case Some(url) =>
        Using(url.openStream())(_.readAllBytes()) match
          case Success(bytes)                    =>
            // In qa/live, the correlationId param here is from the 'second' callback and will *NOT* match
            // the conversation id (aka UploadId) from the original file. In local, since the 'second'
            // callback is made by Stubs, the correlation id *WILL* match the Upload Id, so updating the
            // conversation id in this file with the correlation id will allow us to match the BRE file
            // to the original file submission and update the status correctly.
            val xml = new String(bytes, UTF_8).replace("{{conversationId}}", correlationId)
            ResultT.fromValue(new ByteArrayInputStream(xml.getBytes(UTF_8)))
          case Failure(_: FileNotFoundException) =>
            ResultT.fromError(InternalServerError("File not found exception"))
          case Failure(e)                        =>
            logger.error(s"Unexpected error opening", e)
            ResultT.fromError(InternalServerError("Unexpected error opening file"))

  private def loadSchema(validationType: ValidationType): ResultT[XMLValidationSchema] = {
    val schemaPath = validationType match {
      case CARF          => "data/schemas/CARFXML_v1.5.xsd"
      case BusinessRules => "data/schemas/AEOI_Business_Rule_Result_schema_v0.3.xsd"
    }

    Try {
      val schemaFactory = XMLValidationSchemaFactory
        .newInstance(XMLValidationSchema.SCHEMA_ID_W3C_SCHEMA)

      env.resource(schemaPath).map { url =>
        schemaFactory.createSchema(url)
      }
    } match {
      case Success(Some(validationSchema)) => ResultT.fromValue(validationSchema)
      case Success(None)                   =>
        // Would have to delete schema for test coverage but would rely on test to be guaranteed last, not recommended
        logger.error("[XmlParserService][loadSchema] Schema file cannot be found")
        ResultT.fromError(InternalServerError("Schema file cannot be found"))
      case Failure(e)                      =>
        logger.error(
          s"[XmlParserService][loadSchema] Unexpected error when loading schema: ${e.getMessage}"
        )
        ResultT.fromError(
          InternalServerError(s"Unexpected error when loading schema: ${e.getMessage}")
        )
    }
  }
}
