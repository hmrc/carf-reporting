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

package uk.gov.hmrc.carfreporting.controllers

import play.api.Logging
import play.api.libs.json.JsValue
import play.api.mvc.{Action, ControllerComponents}
import uk.gov.hmrc.carfreporting.models.requests.sdes.CallbackRequest
import uk.gov.hmrc.carfreporting.models.submission.NotificationType.*
import uk.gov.hmrc.carfreporting.models.submission.SubmissionDetailsCache
import uk.gov.hmrc.carfreporting.models.{UploadId, ValidationStatus}
import uk.gov.hmrc.carfreporting.repositories.SubmissionRepository
import uk.gov.hmrc.carfreporting.services.submission.{EmailService, FtsService, SubmissionService}
import uk.gov.hmrc.http.HeaderCarrier
import uk.gov.hmrc.play.bootstrap.backend.controller.BackendController

import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

class FtsCallbackController @Inject() (
    cc: ControllerComponents,
    submissionService: SubmissionService,
    ftsService: FtsService,
    submissionRepository: SubmissionRepository,
    emailService: EmailService
)(implicit e: ExecutionContext)
    extends BackendController(cc)
    with Logging {

  def callback: Action[JsValue] = Action.async(parse.json) { implicit request =>
    request.body
      .validate[CallbackRequest]
      .fold(
        invalid =>
          logger.error(
            s"[SDESCallbackController][callback] Failed to parse request body with message: ${invalid.mkString(",\n")}"
          )
          Future.successful(BadRequest(s"Request body provided is invalid with message: ${invalid.mkString(",\n")}"))
        ,
        valid =>
          valid.notification match {
            case FileProcessingFailure        =>
              logger.warn(s"[SDESCallbackController][callback] There was an error processing the file")
              submissionService.updateFileStatusAsFailure(valid.correlationID, valid.failureReason).value.map {
                case Right(_)    => Ok
                case Left(error) =>
                  logger.warn(
                    s"[SDESCallbackController][callback] Unexpected error with message: ${error.message}"
                  )
                  InternalServerError("Unexpected error")
              }
            case FileReady                    =>
              ftsService.getAndProcessBusinessRulesResponseFile(valid.correlationID.value, valid.filename).value.map {
                case Right(businessRuleFileDetails) =>
                  triggerStatusEmails(businessRuleFileDetails.uploadId, businessRuleFileDetails.validationResult.status)
                  Ok
                case Left(error)                    =>
                  logger.warn(s"[SDESCallbackController][callback] Unexpected error with message: ${error.message}")
                  InternalServerError("Unexpected error")
              }
            case FileProcessed | FileReceived =>
              logger.info(
                s"[SDESCallbackController][callback] Callback received for upload/correlation ID: ${valid.correlationID}, status: ${valid.notification}"
              )
              Future.successful(Ok)
            case FileDelayed                  =>
              logger.info(
                s"[SDESCallbackController][callback] Callback received with status ${FileDelayed.toString} for upload/correlation ID: ${valid.correlationID}"
              )
              Future.successful(Ok)
          }
      )
  }

  private def triggerStatusEmails(uploadId: UploadId, status: ValidationStatus)(implicit hc: HeaderCarrier): Unit = {
    val sendEmails: SubmissionDetailsCache => Future[Unit] = status match {
      case ValidationStatus.Accepted => submission => emailService.sendFilePassedEmails(submission)
      case ValidationStatus.Rejected => submission => emailService.sendFileFailedEmails(submission)
    }

    submissionRepository
      .findByUploadId(uploadId)
      .value
      .flatMap {
        case Right(Some(submission)) => sendEmails(submission)
        case Right(None)             =>
          logger.warn(
            s"[SDESCallbackController][triggerStatusEmails] Submission not found for $uploadId, no emails sent"
          )
          Future.unit
        case Left(error)             =>
          logger.warn(s"[SDESCallbackController][triggerStatusEmails] Error fetching submission $uploadId: $error")
          Future.unit
      }
      .recover { case NonFatal(ex) =>
        logger.warn(s"[SDESCallbackController][triggerStatusEmails] Unexpected error: ${ex.getMessage}")
      }
    ()
  }
}
