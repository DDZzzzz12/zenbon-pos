package org.example.project.features.setup.domain.routes

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.setup.domain.service.FiscalConfigurationService
import org.example.project.infrastructure.errors.PosException
import org.koin.ktor.ext.inject
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException

private val logger = LoggerFactory.getLogger("FiscalConfigurationRoutes")

/**
 * Shop configuration routes owned by the fiscal area: cash-book transfer target, Kassenbuch receipt age
 * and the Kassenmeldung data and PDF. Same paths and handlers as before the split of `ConfigurationRoutes`.
 */
fun Route.fiscalConfigurationRoutes() {
    val configManager by inject<IShopConfigurationManager>()
    val fiscalConfiguration by inject<FiscalConfigurationService>()
    // Renders the Kassenmeldung PDF; the PDF generators are accounting's.
    val documents by inject<KassenbuchDocuments>()

    authenticate("auth-jwt") {
        route("/api/v1/config") {
            /**
             * Get the cash book that receives the daily takings.
             *
             * Description: The book each Z-Bon moves the day's Tageseinnahme into, as an automatic Geldtransit. A null cashBookId means the transfer is switched off, which is the default and a legitimate setting rather than a missing value.
             *
             * Tag: config
             * Path: shopId Shop identifier.
             * Response: 400 shopId is not a number.
             * Response: 401 Missing or invalid bearer token.
             */
            get("/{shopId}/cash-book-transfer-target") {
                val shopId = call.shopIdOrThrow()
                call.respond(
                    HttpStatusCode.OK,
                    ShopConfigurationDto.CashBookTransferTargetResponseDto(
                        shopId = shopId,
                        cashBookId = configManager.getCashBookTransferTargetId(),
                    ),
                )
            }

            /**
             * Set the cash book that receives the daily takings.
             *
             * Description: Requires the system-configuration permission or MANAGER role. A null id switches the automatic transfer off. Any other value must name an active, non-fiscal book of this shop — the fiscal Ladenkasse is the source of the transfer, and a deactivated book would strand the takings where daily operation cannot see them. Only active books are looked up, so a deactivated book answers 404 like an unknown one.
             *
             * Tag: config
             * Path: shopId Shop identifier.
             * Response: 400 shopId is not a number.
             * Response: 401 Missing or invalid bearer token.
             * Response: 403 Caller lacks the system-configuration permission and is not a MANAGER.
             * Response: 404 No active cash book with that id (a deactivated book is not found either).
             * Response: 422 The named book is the fiscal Ladenkasse.
             */
            put("/{shopId}/cash-book-transfer-target") {
                val shopId = call.shopIdOrThrow()
                val request = call.receive<ShopConfigurationDto.UpdateCashBookTransferTargetRequestDto>()
                val targetId = request.cashBookId

                fiscalConfiguration.setCashBookTransferTarget(shopId, targetId)

                call.respond(
                    HttpStatusCode.OK,
                    ShopConfigurationDto.CashBookTransferTargetResponseDto(shopId = shopId, cashBookId = targetId),
                )
            }

            /**
             * Get the Kassenbuch Beleg-date age limit.
             *
             * Description: How many days back a new cash-book entry's Beleg (receipt) date may lie. A Beleg date inside an already closed period is accepted — the entry books into the open period by its booking time — so this limit is the only backdating bound. Defaults to 31 days when unset.
             *
             * Tag: config
             * Path: shopId Shop identifier.
             * Response: 400 shopId is not a number.
             * Response: 401 Missing or invalid bearer token.
             */
            get("/{shopId}/kassenbuch-beleg-age") {
                val shopId = call.shopIdOrThrow()
                call.respond(
                    HttpStatusCode.OK,
                    ShopConfigurationDto.KassenbuchBelegAgeResponseDto(
                        shopId = shopId,
                        maxAgeDays = configManager.getKassenbuchMaxBelegAgeDays(),
                    ),
                )
            }

            /**
             * Set the Kassenbuch Beleg-date age limit.
             *
             * Description: Requires the system-configuration permission or MANAGER role. The limit must lie between 1 and 366 days.
             *
             * Tag: config
             * Path: shopId Shop identifier.
             * Response: 400 shopId is not a number, or the body is missing maxAgeDays.
             * Response: 401 Missing or invalid bearer token.
             * Response: 403 Caller lacks the system-configuration permission and is not a MANAGER.
             * Response: 422 maxAgeDays is outside 1..366.
             */
            put("/{shopId}/kassenbuch-beleg-age") {
                val shopId = call.shopIdOrThrow()
                val maxAgeDays = call.receive<ShopConfigurationDto.UpdateKassenbuchBelegAgeRequestDto>().maxAgeDays
                fiscalConfiguration.setKassenbuchBelegAge(shopId, maxAgeDays)
                call.respond(
                    HttpStatusCode.OK,
                    ShopConfigurationDto.KassenbuchBelegAgeResponseDto(shopId = shopId, maxAgeDays = maxAgeDays),
                )
            }

            /**
             * Get the Kassenmeldung data.
             *
             * Description: Requires MANAGER role. Aggregates shop details, the eAS configuration and live TSE data into the single record § 146a Abs. 4 AO requires to be reported to ELSTER.
             *
             * Tag: config
             * Path: shopId Shop identifier.
             * Response: 400 shopId is not a number.
             * Response: 401 Missing or invalid bearer token.
             * Response: 403 Caller is not a MANAGER.
             * Response: 404 Shop details or the eAS configuration are missing, so the report cannot be assembled.
             * Response: 500 The Kassenmeldung data could not be assembled.
             */
            get("/{shopId}/kassen-meldung") {
                val shopId = call.kassenMeldungShopId()
                val response = kassenMeldungOrThrow(shopId, "Failed to retrieve Kassenmeldung data") { fiscalConfiguration.kassenMeldung(shopId) }
                call.respond(HttpStatusCode.OK, response)
            }

            /**
             * Download the Kassenmeldung as a PDF.
             *
             * Description: Requires MANAGER role. Renders the same Kassenmeldung record as an A4 PDF for the ELSTER submission, returned as a kassenmeldung.pdf attachment.
             *
             * Tag: config
             * Path: shopId Shop identifier.
             * Response: 400 shopId is not a number.
             * Response: 401 Missing or invalid bearer token.
             * Response: 403 Caller is not a MANAGER.
             * Response: 404 Shop details or the eAS configuration are missing, so the report cannot be assembled.
             * Response: 500 The PDF could not be generated.
             */
            get("/{shopId}/kassen-meldung/pdf") {
                val shopId = call.kassenMeldungShopId()
                val pdfBytes =
                    kassenMeldungOrThrow(shopId, "Failed to generate Kassenmeldung PDF") {
                        documents.kassenmeldungPdf(fiscalConfiguration.kassenMeldung(shopId))
                    }
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"kassenmeldung.pdf\"")
                call.respondBytes(pdfBytes, ContentType.Application.Pdf)
            }
        }
    }
}

/** The `{shopId}` of a Kassenmeldung route; a non-number is a 400 problem+json (follow-up 33). */
private fun ApplicationCall.kassenMeldungShopId(): Long =
    parameters["shopId"]?.toLongOrNull()
        ?: throw PosException(PosErrorCode.INVALID_REQUEST, HttpStatusCode.BadRequest, "Invalid shop ID")

/**
 * Runs a Kassenmeldung read, mapping its failures to problem+json through `StatusPages`: missing shop details or eAS
 * configuration (`NoSuchElementException`) is a 404, any other failure a 500 with [failure] as its detail.
 */
private suspend fun <T> kassenMeldungOrThrow(
    shopId: Long,
    failure: String,
    block: suspend () -> T,
): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: PosException) {
        throw e
    } catch (e: NoSuchElementException) {
        throw PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, e.message ?: "Not found", cause = e)
    } catch (e: Exception) {
        logger.error("$failure for shopId: $shopId", e)
        throw PosException(PosErrorCode.INTERNAL_ERROR, HttpStatusCode.InternalServerError, failure, cause = e)
    }
