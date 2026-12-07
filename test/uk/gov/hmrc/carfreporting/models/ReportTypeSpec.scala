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

package uk.gov.hmrc.carfreporting.models

import play.api.libs.json.*
import uk.gov.hmrc.carfreporting.base.SpecBase

class ReportTypeSpec extends SpecBase {

  "ReportType" - {

    ".description" - {
      "must give the wording used in the emails and on the check your file details page" in {
        val expected = List(
          ReportType.TestData                                        -> "Test data",
          ReportType.NilReport                                       -> "No reportable information",
          ReportType.NotificationOfReportingOutsideUk                ->
            "Notification that this RCASP elects to report in another country outside the UK",
          ReportType.NewInformation                                  -> "New information",
          ReportType.AdditionalInformationForExistingReport          -> "Additional information for an existing report",
          ReportType.DeletionOfExistingReport                        -> "Deletion of the whole of an existing report",
          ReportType.CorrectedInformationForExistingReport           -> "Corrected information for an existing report",
          ReportType.DeletedInformationForExistingReport             ->
            "Deletion of selected information from an existing report",
          ReportType.CorrectedAndDeletedInformationForExistingReport ->
            "Corrected and deleted information for an existing report",
          ReportType.ReportableInformationFallback                   -> "Reportable information"
        )

        expected.foreach { case (reportType, description) =>
          reportType.description mustBe description
        }

        expected.map(_._1).toSet mustBe ReportType.values.toSet
      }
    }

    "JSON format" - {
      "must write each case as its name" in {
        ReportType.values.foreach { reportType =>
          Json.toJson(reportType) mustBe JsString(reportType.toString)
        }
      }

      "must write NewInformation as the string \"NewInformation\"" in {
        Json.toJson(ReportType.NewInformation) mustBe JsString("NewInformation")
      }

      "must round trip every case" in {
        ReportType.values.foreach { reportType =>
          Json.toJson(reportType).as[ReportType] mustBe reportType
        }
      }

      "must fail to read an unknown name" in {
        JsString("NotARealReportType").validate[ReportType] mustBe a[JsError]
      }

      "must be case sensitive" in {
        JsString("newinformation").validate[ReportType] mustBe a[JsError]
      }

      "must fail to read a value that is not a string" in {
        List(JsNumber(1), JsBoolean(true), JsNull, Json.obj(), Json.arr("NewInformation")).foreach { json =>
          json.validate[ReportType] mustBe a[JsError]
        }
      }
    }
  }
}
