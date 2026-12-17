package app.cash.backfila.dashboard

import app.cash.backfila.ui.components.DashboardPageLayout
import app.cash.backfila.ui.pages.BackfillShowAction
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.p
import misk.exceptions.BadRequestException
import misk.security.authz.Authenticated
import misk.tailwind.Link
import misk.web.Get
import misk.web.PathParam
import misk.web.Response
import misk.web.ResponseBody
import misk.web.ResponseContentType
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes

@Singleton
class EditPartitionCursorAction @Inject constructor(
  private val getBackfillStatusAction: GetBackfillStatusAction,
  private val dashboardPageLayout: DashboardPageLayout,
) : WebAction {

  @Get(PATH)
  @ResponseContentType(MediaTypes.TEXT_HTML)
  @Authenticated(capabilities = ["users"])
  fun get(
    @PathParam id: Long,
    @PathParam partitionId: Long,
  ): Response<ResponseBody> {
    val backfill = getBackfillStatusAction.status(id)

    val partition = backfill.partitions.find { it.id == partitionId }
      ?: throw BadRequestException("Partition $partitionId not found in backfill $id")

    val partitionName = partition.name
    val cursorSnapshot = partition.pkey_cursor
    val rangeEnd = partition.pkey_end
    val rangeEndEditable = isRangeEndEditable(rangeEnd, backfill.unit)

    return Response(
      dashboardPageLayout.newBuilder()
        .title("Edit Partition - $partitionName")
        .breadcrumbLinks(
          Link("Backfill #$id", BackfillShowAction.path(id)),
          Link("Edit Partition", path(id, partitionId)),
        )
        .buildHtmlResponseBody {
          div("space-y-6 max-w-2xl mx-auto py-8") {
            h1("text-xl font-semibold") {
              +"Edit Partition: $partitionName"
            }

            div("rounded-md bg-yellow-50 p-4 mb-6") {
              div("flex") {
                div("flex-shrink-0") {
                  // Warning icon
                  div("h-5 w-5 text-yellow-400") {
                    +"⚠️"
                  }
                }
                div("ml-3") {
                  h1("text-sm font-medium text-yellow-800") {
                    +"Warning: Editing partition bounds can skip records"
                  }
                  div("mt-2 text-sm text-yellow-700") {
                    p {
                      +"Moving the cursor can skip or repeat records. Lowering the range end excludes later records. The end is not checked against the start or the cursor: an end at or before the cursor completes the partition, and an end before the start completes it without processing any records. Use the client's key format and range-end convention."
                    }
                  }
                }
              }
            }

            form {
              method = FormMethod.get
              action = EditPartitionCursorHandlerAction.path(id, partitionId)

              input {
                type = InputType.hidden
                name = "cursor_snapshot"
                value = cursorSnapshot ?: ""
              }
              input {
                type = InputType.hidden
                name = "range_end_snapshot"
                value = rangeEnd ?: ""
              }

              div("space-y-4") {
                div {
                  label("block text-sm font-medium text-gray-700") {
                    htmlFor = "current_cursor"
                    +"Current Cursor"
                  }
                  div("mt-1") {
                    input(classes = "block w-full rounded-md border-0 py-1.5 text-gray-900 shadow-sm ring-1 ring-inset ring-gray-300 placeholder:text-gray-400 focus:ring-2 focus:ring-inset focus:ring-indigo-600 sm:text-sm sm:leading-6") {
                      type = InputType.text
                      attributes["id"] = "current_cursor"
                      value = cursorSnapshot ?: "Not started"
                      disabled = true
                    }
                  }
                }

                div {
                  label("block text-sm font-medium text-gray-700") {
                    htmlFor = "new_cursor"
                    +"New Cursor"
                  }
                  div("mt-1") {
                    input(classes = "block w-full rounded-md border-0 py-1.5 text-gray-900 shadow-sm ring-1 ring-inset ring-gray-300 placeholder:text-gray-400 focus:ring-2 focus:ring-inset focus:ring-indigo-600 sm:text-sm sm:leading-6") {
                      type = InputType.text
                      name = "new_cursor"
                      attributes["id"] = "new_cursor"
                    }
                  }
                  p("mt-2 text-sm text-gray-500") {
                    +"Leave blank to keep the current cursor."
                  }
                }

                div {
                  label("block text-sm font-medium text-gray-700") {
                    htmlFor = "new_range_end"
                    +"New Range End"
                  }
                  div("mt-1") {
                    input(classes = "block w-full rounded-md border-0 py-1.5 text-gray-900 shadow-sm ring-1 ring-inset ring-gray-300 placeholder:text-gray-400 focus:ring-2 focus:ring-inset focus:ring-indigo-600 sm:text-sm sm:leading-6") {
                      type = InputType.text
                      name = "new_range_end"
                      attributes["id"] = "new_range_end"
                      placeholder = rangeEnd ?: "No range end"
                      disabled = !rangeEndEditable
                    }
                  }
                  p("mt-2 text-sm text-gray-500") {
                    +"Leave blank to keep the current end. Changing the end restarts counting over the new range when resumed. Only partitions with an existing UTF-8 end support this edit. The end cannot be edited for backfills measured in segments (DynamoDB) or bytes (S3)."
                  }
                }

                div("flex justify-end gap-3") {
                  a(href = BackfillShowAction.path(id), classes = "rounded-md bg-white px-3 py-2 text-sm font-semibold text-gray-900 shadow-sm ring-1 ring-inset ring-gray-300 hover:bg-gray-50") {
                    +"Cancel"
                  }
                  button(classes = "rounded-md bg-indigo-600 px-3 py-2 text-sm font-semibold text-white shadow-sm hover:bg-indigo-500 focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-indigo-600") {
                    type = ButtonType.submit
                    +"Update Partition"
                  }
                }
              }
            }
          }
        },
    )
  }

  private fun isRangeEndEditable(rangeEnd: String?, unit: String?) =
    rangeEnd != null &&
      UTF8_REPLACEMENT_CHARACTER !in rangeEnd &&
      EditPartitionCursorHandlerAction.supportsRangeEndEdit(unit)

  companion object {
    private const val PATH = "/backfills/{id}/partitions/{partitionId}/edit-cursor"
    private const val UTF8_REPLACEMENT_CHARACTER = '\uFFFD'

    fun path(id: Long, partitionId: Long) = PATH
      .replace("{id}", id.toString())
      .replace("{partitionId}", partitionId.toString())
  }
}
