package org.example.project.features.customexport.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.customexport.CustomExportDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.error.PosErrorCode
import org.example.project.db.EngineKind
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.export.csv.CsvValue
import org.example.project.export.csv.SpreadsheetCsvWriter
import org.example.project.features.customexport.data.query.DetailQuery
import org.example.project.features.customexport.data.query.ExportDetailReducer
import org.example.project.features.customexport.data.query.ExportQuery
import org.example.project.features.customexport.data.query.ExportSqlRenderer
import org.example.project.features.customexport.data.query.KotlinReduction
import org.example.project.features.customexport.data.query.OrderItem
import org.example.project.features.customexport.data.query.SelectItem
import org.example.project.features.customexport.data.repository.ExportQueryRepository
import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.Cardinality
import org.example.project.features.customexport.domain.catalogue.ExportAggregateField
import org.example.project.features.customexport.domain.catalogue.ExportCatalogue
import org.example.project.features.customexport.domain.catalogue.ExportField
import org.example.project.features.customexport.domain.catalogue.ExportFieldResolver
import org.example.project.features.customexport.domain.catalogue.ExportFieldType
import org.example.project.features.customexport.domain.catalogue.ExportOffering
import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.ExportRelationPath
import org.example.project.features.customexport.domain.catalogue.ExportSubject
import org.example.project.features.customexport.domain.catalogue.ExportTableRegistry
import org.example.project.features.customexport.domain.catalogue.RelationHop
import org.example.project.features.customexport.domain.models.ExportDefinitionFieldRecord
import org.example.project.features.customexport.domain.models.ExportDefinitionRecord
import org.example.project.features.customexport.domain.models.NewExportDefinition
import org.example.project.features.customexport.domain.repository.ExportDefinitionRepository
import org.example.project.features.customexport.domain.service.CustomExportService
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.TestOnlyApi
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * See [CustomExportService]. Every method that touches a table does so inside its own [Transactor.run] —
 * routes hold no transaction.
 *
 * The class has one recurring shape worth naming: **validation happens on write, brokenness is
 * decided on read**. A key that does not resolve is refused at save time, because the catalogue is
 * known then and storing a key we already know is wrong helps nobody. A key that stops resolving
 * *later* — because the catalogue changed under a definition that was valid when it was saved — is
 * not a rejection but a fact, reported on the definition so the operator can see it, fix it or delete
 * it. Running it with the columns that still resolve is the one option not on the table: a CSV that
 * is quietly one column short is worse than no CSV.
 */
class CustomExportServiceImpl(
    private val tx: Transactor,
    private val definitions: ExportDefinitionRepository,
    private val shops: ShopInfoRepository,
    /** Runs the rendered export statements; the only class that does. */
    private val queries: ExportQueryRepository,
    /** The engine the statements are rendered for — see [ExportSqlRenderer]. */
    engineKind: EngineKind,
    /**
     * The most data rows one run will write.
     *
     * A parameter rather than a constant so a test can prove the truncation path without inserting
     * a hundred thousand partners; production never passes it. It is a guard on this process's
     * memory — the whole file is built in a `ByteArrayOutputStream` before anything is streamed —
     * not a paging feature, which is why an operator cannot raise it.
     */
    private val rowCap: Int = DEFAULT_ROW_CAP,
    /**
     * The most tables one run may join.
     *
     * Depth 2 plus default-deny already bounds this; the cap is what stops a later registry expansion
     * from turning one click into a join nobody reviewed. A parameter so a test can drive the refusal
     * without a wide schema; production never passes it.
     */
    private val maxJoinedTables: Int = DEFAULT_MAX_JOINED_TABLES,
    /**
     * The most aggregate columns one definition may select.
     *
     * Applied at **save** and again at **run**, and the second is not redundant: this is a
     * constructor parameter, so a definition saved under one value is run under whatever the running
     * process holds. Save-time refusal is what stops an operator storing a definition the runner will
     * reject; run-time refusal is what keeps the bound true for definitions saved before it.
     *
     * Unlike an ordinary column, which is read off a row the query was fetching anyway, every
     * aggregate costs a pass over the related table: a correlated scalar subquery evaluated **once per
     * row**, or — for a Kotlin-reduced one — a detail query over every kept row's related rows. At
     * [rowCap] that is a hundred thousand related lookups per aggregate column. Ordinary columns stay
     * uncapped for the same reason: they cost nothing per row.
     *
     * A parameter so a test can drive the refusal without a definition wide enough to hit the real
     * limit — a guard no test can reach is a guard nobody knows works. Production never passes it.
     */
    private val maxAggregateColumns: Int = DEFAULT_MAX_AGGREGATE_COLUMNS,
) : CustomExportService {
    private val renderer = ExportSqlRenderer(engineKind)
    private val detailReducer = ExportDetailReducer(renderer, queries::fetchDetail)

    /**
     * No transaction: the catalogue is declared in Kotlin, not reflected from the schema, so this
     * method reads no table.
     */
    override suspend fun catalogue(held: Set<Capability>): List<CustomExportDto.SubjectDto> =
        ExportCatalogue.visibleTo(held).map { visible ->
            CustomExportDto.SubjectDto(
                key = visible.subject.key,
                label = visible.subject.label,
                fields =
                    visible.fields.map { field ->
                        CustomExportDto.FieldDto(
                            key = field.key,
                            label = field.label,
                            // The enum *name*, not its ordinal — see the DTO container's KDoc.
                            type = field.type.name,
                            group = field.group,
                            // Read off the offering's type, never off the `~` in its key: the key's
                            // shape is a server-side encoding the client must not depend on.
                            isAggregate = field is ExportAggregateField,
                        )
                    },
                toggles = visible.subject.toggles.map { CustomExportDto.ToggleDto(it.key, it.label) },
                hasDateFilter = visible.subject.dateColumn != null,
                // Service-wide, repeated per subject: the picker renders one subject at a time and
                // gates on this rather than on a constant of its own that would drift from ours.
                maxAggregateColumns = maxAggregateColumns,
            )
        }

    override suspend fun list(): List<CustomExportDto.DefinitionDto> =
        tx.run {
            definitions.listForShop(currentShop().shopId).map { it.toDto() }
        }

    /**
     * Looked up by id alone, without the shop constraint [list] applies.
     *
     * A known single-shop assumption, and deliberately the same one `SupplierServiceImpl`'s
     * `requireSupplier` makes. Diverging here would leave the codebase with two conventions and no
     * recorded decision; multi-shop work has to sweep every such lookup together, and should find
     * them consistent when it does.
     */
    override suspend fun get(id: Long): CustomExportDto.DefinitionDto? =
        tx.run {
            definitions.findById(id)?.toDto()
        }

    override suspend fun save(
        request: CustomExportDto.SaveDefinitionRequestDto,
        held: Set<Capability>,
        employeeId: String?,
    ): CustomExportDto.DefinitionDto {
        val subject = validated(request, held)
        val dateFrom = parseBound(request.dateFrom, "dateFrom")
        val dateTo = parseBound(request.dateTo, "dateTo")

        return tx.run(write = true) {
            definitions
                .create(request.toNewDefinition(currentShop().shopId, employeeId, subject, dateFrom, dateTo))
                .toDto()
        }
    }

    /**
     * Replaces a stored definition in place — same id, same author, same shop, same subject.
     *
     * Runs exactly the validation [save] runs, through the one [validated], so an edit cannot store
     * what a fresh save would refuse. The columns are replaced wholesale rather than diffed: the
     * request *is* the whole column list, and a diff would be a second place for position clashes to
     * arise. Before this existed the editor could only POST, so every edit silently saved a copy.
     */
    override suspend fun update(
        id: Long,
        request: CustomExportDto.SaveDefinitionRequestDto,
        held: Set<Capability>,
    ): CustomExportDto.DefinitionDto {
        val subject = validated(request, held)
        val dateFrom = parseBound(request.dateFrom, "dateFrom")
        val dateTo = parseBound(request.dateTo, "dateTo")

        return tx.run(write = true) {
            val definition = definitions.findById(id) ?: throw definitionNotFound(id)
            // The server half of the editor's locked Datenbereich picker: a definition's subject is
            // what one row of its file *is*, so a different subject is a different export.
            if (definition.subjectKey != subject.key) {
                reject("The subject of a saved export cannot be changed; save a new export for '${subject.key}' instead")
            }
            // Shop and author are kept by the repository; the header and the columns are replaced wholesale.
            definitions
                .update(id, request.toNewDefinition(definition.shopId, definition.createdByEmployeeId, subject, dateFrom, dateTo))
                ?.toDto()
                ?: throw definitionNotFound(id)
        }
    }

    /**
     * Everything [save] and [update] refuse before touching a table, returning the resolved subject.
     *
     * One function for both writes, so an edit is checked against the same catalogue, the same
     * capability requirements, the same aggregate cap and the same suppression rule as a new save.
     */
    @OptIn(TestOnlyApi::class)
    private fun validated(
        request: CustomExportDto.SaveDefinitionRequestDto,
        held: Set<Capability>,
    ): ExportSubject {
        if (request.name.trim().isEmpty()) reject("An export definition needs a name")
        // An export of no columns is a mistake, not a request: it would produce a file of empty rows.
        if (request.fields.isEmpty()) reject("An export definition needs at least one field")

        val subject =
            ExportCatalogue.subject(request.subjectKey)
                ?: reject("Unknown export subject '${request.subjectKey}'")
        // Before `requireUsable`, so a suppressed aggregate is refused with the reason rather than as
        // an unknown key: the catalogue no longer offers it, so the generic refusal would fire first
        // and tell the operator nothing about why no export summarises figures per person.
        suppressedAggregateAmong(subject, request.fields.map { it.fieldKey })?.let { rejectSuppressed(subject, it, ::reject) }
        request.fields.forEach { requireUsable(it.fieldKey, subject, held) }
        // Refused here, not only in `run`. A definition the runner will reject is worse than a
        // rejected save: the operator learns about it when they press *Herunterladen*, and the stored
        // definition is then permanently un-runnable until somebody edits it.
        //
        // Every key resolved above, so `mapNotNull` drops nothing — an unresolvable key already left
        // through `requireUsable`.
        requireWithinAggregateCap(
            request.fields.mapNotNull { ExportFieldResolver.fieldFor(it.fieldKey, subject.allOfferings) },
        )
        requireDistinctPositions(request.fields)
        request.enabledToggles.forEach { key ->
            if (subject.toggles.none { it.key == key }) {
                reject("Unknown toggle '$key' for subject '${subject.key}'")
            }
        }
        requireDateFilterApplies(subject, request.dateFrom, request.dateTo)
        return subject
    }

    /** What [save] and [update] write, shared so both normalise the request the same way. */
    private fun CustomExportDto.SaveDefinitionRequestDto.toNewDefinition(
        shopId: Long,
        createdByEmployeeId: String?,
        subject: ExportSubject,
        dateFrom: LocalDateTime?,
        dateTo: LocalDateTime?,
    ) = NewExportDefinition(
        shopId = shopId,
        name = name.trim(),
        subjectKey = subject.key,
        createdByEmployeeId = createdByEmployeeId,
        dateFrom = dateFrom,
        dateTo = dateTo,
        // Null rather than "[]" for the empty case, so "no toggle was ever switched on"
        // and "the empty set was stored" do not become two shapes meaning one thing.
        enabledToggles = enabledToggles.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) },
        fields = fields.map { ExportDefinitionFieldRecord(it.fieldKey, it.position, it.heading) },
    )

    override suspend fun delete(id: Long) {
        tx.run(write = true) {
            // The child rows go with it through the table's CASCADE, not by hand.
            if (!definitions.delete(id)) throw definitionNotFound(id)
        }
    }

    /**
     * See [CustomExportService.run].
     *
     * Deliberately a short orchestration of named steps — resolve, plan, fetch, reduce, write. Every
     * rule this feature has converges on this one call, and a single long method is how one of them
     * ends up silently missing.
     *
     * Everything that reads a table — the definition, the main query and the detail queries over the
     * kept rows — runs in one REPEATABLE READ transaction, so the file is one consistent snapshot: under
     * Postgres's default READ COMMITTED each statement would see its own, and an invoice committed
     * between the main query and a detail query could count in a row's `Umsatz` but not its `Anzahl`.
     * (SQLite ignores the level; its readers see one snapshot anyway.) The CSV is written after it has
     * closed.
     */
    @OptIn(TestOnlyApi::class)
    override suspend fun run(
        definitionId: Long,
        held: Set<Capability>,
    ): CustomExportDto.RunResultDto {
        val fetched =
            tx.run(isolation = Isolation.REPEATABLE_READ) {
                val definition =
                    definitions.findById(definitionId)
                        ?: throw PosException(
                            PosErrorCode.RESOURCE_NOT_FOUND,
                            HttpStatusCode.NotFound,
                            "Export definition $definitionId not found",
                        )
                val subject = resolveSubject(definition)
                val offerings = resolveColumns(definition, subject, held)
                val select = SelectList()
                val columns = offerings.map { (offering, heading) -> ResolvedColumn(offering, select.indexFor(offering, subject, definition), heading) }
                val query =
                    ExportQuery(
                        root = subject.root,
                        joins = joinSourceFor(subject, columns.mapNotNull { (it.offering as? ExportField)?.key }),
                        select = select.items,
                        where = rowFilter(definition, subject),
                        // Ordered before the cap, so the rows kept are the earliest, and every run of an
                        // unchanged definition yields the same file.
                        orderBy = rowOrder(subject),
                        // One more than we will keep: that single extra row is how we know the query
                        // matched more than the cap without paying for a second COUNT over the same
                        // predicate.
                        limit = rowCap + 1,
                    )
                val rows = queries.fetch(renderer.render(query), select.types)
                val truncated = rows.size > rowCap
                val kept = if (truncated) rows.take(rowCap) else rows
                FetchedExport(definition.name, columns, cellsOf(columns, kept, definition), truncated)
            }

        return CustomExportDto.RunResultDto(
            fileName = fileNameFor(fetched.name),
            bytes = writeCsv(fetched.columns, fetched.cells),
            rowCount = fetched.cells.size,
            truncated = fetched.truncated,
        )
    }

    /** What one run read, carried out of its transaction to be written as CSV. */
    private class FetchedExport(
        val name: String,
        val columns: List<ResolvedColumn>,
        val cells: List<List<Any?>>,
        val truncated: Boolean,
    )

    /**
     * One column of the output: which catalogue offering feeds it, which cell of the main query's row
     * it reads, and under which heading.
     *
     * Resolved once, in `position` order, and then carried through both the heading row and every data
     * row — so the two cannot drift apart. For a Kotlin-reduced aggregate [index] is its hidden anchor
     * column: the cell is the reduction looked up by that row's anchor.
     */
    private data class ResolvedColumn(
        val offering: ExportOffering,
        val index: Int,
        val heading: String,
    ) {
        val kotlinReduced: ExportAggregateField?
            get() = (offering as? ExportAggregateField)?.takeIf { KotlinReduction.isKotlinReduced(it.aggregate) }
    }

    /**
     * The main query's select list, built as the columns are resolved, with the type each cell is read
     * as (`null` for a hidden anchor). A repeated item with the same type is selected once.
     */
    private inner class SelectList {
        private val entries = mutableListOf<Pair<SelectItem, ExportFieldType?>>()

        val items: List<SelectItem> get() = entries.map { it.first }
        val types: List<ExportFieldType?> get() = entries.map { it.second }

        /**
         * The cell [offering] reads. The `when` is exhaustive over the sealed [ExportOffering], which is
         * what stops a future third kind from being silently dropped from every export that ticks it.
         */
        fun indexFor(
            offering: ExportOffering,
            subject: ExportSubject,
            definition: ExportDefinitionRecord,
        ): Int =
            when (offering) {
                is ExportField -> add(SelectItem.Column(offering.table, offering.column), offering.type)
                is ExportAggregateField ->
                    if (KotlinReduction.isKotlinReduced(offering.aggregate)) {
                        val anchor = anchorOf(offering)
                        check(anchor.fromTable == subject.root) {
                            "Aggregate '${offering.key}' is not correlated through the subject's root '${subject.root}'"
                        }
                        add(SelectItem.Column(anchor.fromTable, anchor.fromColumn), null)
                    } else {
                        add(sqlAggregate(offering, definition), offering.type)
                    }
            }

        private fun add(
            item: SelectItem,
            type: ExportFieldType?,
        ): Int {
            val entry = item to type
            val existing = entries.indexOf(entry)
            if (existing >= 0) return existing
            entries += entry
            return entries.lastIndex
        }
    }

    /**
     * An aggregate SQL reduces portably, as its correlated subquery: `COUNT`, or `MIN`/`MAX` over a date.
     *
     * The subquery is correlated through the path's first hop and its remaining hops are INNER-joined,
     * so the related rows are anchored to one root row — which the outer query has already narrowed to
     * the current shop, so no shop predicate is repeated inside. The definition's Zeitraum reaches it
     * only as the field's [period scope][periodScope], a different predicate on a different table's
     * column from the outer date filter.
     *
     * Any other function over any other type is a catalogue declaration the runner cannot reduce
     * portably, and fails loudly rather than producing a figure through a float.
     */
    private fun sqlAggregate(
        field: ExportAggregateField,
        definition: ExportDefinitionRecord,
    ): SelectItem {
        val aggregate = field.aggregate
        val scope = periodScope(field, definition.dateFrom, definition.dateTo)
        return when (aggregate.function) {
            AggregateFunction.COUNT -> SelectItem.Count(field.path.hops, scope)
            AggregateFunction.MIN, AggregateFunction.MAX -> {
                check(aggregate.type == ExportFieldType.DATE) {
                    "Aggregate '${field.key}' is a ${aggregate.function} over ${aggregate.type}, which is reduced neither in SQL nor in Kotlin"
                }
                val column = checkNotNull(aggregate.column) { "Aggregate '${aggregate.key}' reduces values but names no column." }
                SelectItem.DateBound(aggregate.function, field.path.hops, field.table, column, scope)
            }
            AggregateFunction.SUM, AggregateFunction.LIST ->
                error("Aggregate '${field.key}' (${aggregate.function} over ${aggregate.type}) cannot be reduced in SQL")
        }
    }

    /** The first hop of [field]'s path — the one its related rows are correlated through. */
    private fun anchorOf(field: ExportAggregateField): RelationHop =
        checkNotNull(field.path.hops.firstOrNull()) {
            "Aggregate '${field.key}' has no hops, so there is no relation to correlate its rows through."
        }

    /**
     * The period bounds of a [scoped][ExportAggregateField.periodScoped] aggregate, or null.
     *
     * An unscoped field has none, and neither has a scoped one under a definition with no Zeitraum —
     * "all time" is what no bound means, the same answer the unscoped twin gives. Inclusive at both
     * ends, matching the outer date filter.
     *
     * A scoped field whose table declares no period column is a contradiction the catalogue cannot
     * produce (`ExportRelationPath.twinsOf` mints the twin only when there is one); reaching it fails
     * loudly, because an unbounded figure under a `(Zeitraum)` heading is a wrong number nothing in the
     * file discloses. An invoice with **no** issue date satisfies neither bound and drops out of the
     * scoped twin only — there is no date on which it falls inside the Zeitraum.
     */
    private fun periodScope(
        field: ExportAggregateField,
        dateFrom: LocalDateTime?,
        dateTo: LocalDateTime?,
    ): ExportPredicate? {
        if (!field.periodScoped) return null
        if (dateFrom == null && dateTo == null) return null
        val periodColumn =
            checkNotNull(ExportTableRegistry.entryFor(field.table)?.periodColumn) {
                "Aggregate '${field.key}' is offered as period-scoped, but table '${field.table}' " +
                    "declares no period column to bound it on. Bounding nothing under a '(Zeitraum)' label " +
                    "would report a lifetime figure as a period one."
            }
        return allOf(bounds(field.table, periodColumn, dateFrom, dateTo))
    }

    /** Inclusive `>=`/`<=` bounds on `table.column`, bound as the fixed-width text every engine compares correctly. */
    private fun bounds(
        table: String,
        column: String,
        dateFrom: LocalDateTime?,
        dateTo: LocalDateTime?,
    ): List<ExportPredicate> =
        buildList {
            dateFrom?.let { add(ExportPredicate.AtLeast(table, column, LocalDateTimeTextAdapter.encode(it))) }
            dateTo?.let { add(ExportPredicate.AtMost(table, column, LocalDateTimeTextAdapter.encode(it))) }
        }

    /** [parts] ANDed, or null when there are none. */
    private fun allOf(parts: List<ExportPredicate>): ExportPredicate? =
        when (parts.size) {
            0 -> null
            1 -> parts.single()
            else -> ExportPredicate.And(parts)
        }

    /**
     * Every cell of every kept row, in column order: a main-query cell as read, or a Kotlin-reduced
     * aggregate looked up by the row's anchor. An anchor with no related row gets `null`, a blank cell,
     * exactly as SQL's reduction over no rows did.
     */
    private fun cellsOf(
        columns: List<ResolvedColumn>,
        kept: List<List<Any?>>,
        definition: ExportDefinitionRecord,
    ): List<List<Any?>> {
        val reductions =
            columns
                .mapNotNull { it.kotlinReduced?.let { field -> field to it.index } }
                .distinctBy { (field, _) -> field.key }
                .associate { (field, index) -> field.key to reduceDetail(field, kept.mapNotNull { it[index] }, definition) }
        return kept.map { row ->
            columns.map { column ->
                val field = column.kotlinReduced
                if (field == null) row[column.index] else reductions.getValue(field.key)[row[column.index]?.toString()]
            }
        }
    }

    /** One Kotlin-reduced aggregate over the related rows of [anchors]; see [ExportDetailReducer]. */
    private fun reduceDetail(
        field: ExportAggregateField,
        anchors: List<Any>,
        definition: ExportDefinitionRecord,
    ): Map<String, Any?> {
        if (anchors.isEmpty()) return emptyMap()
        val aggregate = field.aggregate
        val valueColumn = checkNotNull(aggregate.column) { "Aggregate '${aggregate.key}' reduces values but names no column." }
        val detail =
            DetailQuery(
                hops = field.path.hops,
                valueTable = field.table,
                valueColumn = valueColumn,
                orderTable = aggregate.orderColumn?.let { field.table },
                orderColumn = aggregate.orderColumn,
                scope = periodScope(field, definition.dateFrom, definition.dateTo),
                anchors = anchors,
            )
        return detailReducer.reduce(detail, aggregate.function, aggregate.type)
    }

    /**
     * The subject the definition names, or a refusal.
     *
     * Brokenness is reported on read ([list]/[get]) and refused on run. There is nothing sensible to
     * produce from a definition whose subject the catalogue lost: not an empty file, not a partial
     * one.
     */
    private fun resolveSubject(definition: ExportDefinitionRecord): ExportSubject =
        ExportCatalogue.subject(definition.subjectKey)
            ?: rejectBroken("Export definition ${definition.id} names an unknown subject '${definition.subjectKey}'")

    /**
     * Every stored field key resolved against today's catalogue and checked against [held], in
     * `position` order, as the offering and its heading.
     *
     * Two refusals, and neither degrades into a blank column:
     *
     * - A key the catalogue no longer knows makes the definition broken. Running the rest would hand
     *   the operator a file that is quietly one column short — the failure this feature exists to
     *   avoid, and one nobody notices until a reconciliation disagrees.
     * - A field [held] does not cover — including any capability on the *path* it is reached
     *   through, not only its own table's — is refused **naming the capability**, because the runner is not
     *   necessarily the author: a definition is shared and outlives whoever built it, so save-time
     *   validation says nothing about who is running it today.
     */
    private fun resolveColumns(
        definition: ExportDefinitionRecord,
        subject: ExportSubject,
        held: Set<Capability>,
    ): List<Pair<ExportOffering, String>> {
        // Already in position order: the repository guarantees it.
        val stored = definition.fields
        if (stored.isEmpty()) rejectBroken("Export definition ${definition.id} has no columns")

        // `allOfferings`, not `allFields`: a stored aggregate key resolves against the same list its
        // column siblings do, or every saved aggregate would be reported as a key the catalogue no
        // longer knows — a definition refused as broken the moment it was saved.
        //
        // Bound once: it walks the schema graph on every read, and the loops below would otherwise
        // re-walk it per stored key.
        val offered = subject.allOfferings
        // The run-time half of the aggregate suppression, and the reason it is here rather than only
        // in [save]: a definition saved before a subject stopped offering aggregates — or written by
        // hand against the table — must not run. Checked before the unknown-key refusal below, which
        // would otherwise swallow it and report a privacy decision as a broken definition.
        suppressedAggregateAmong(subject, stored.map { it.fieldKey })?.let { rejectSuppressed(subject, it, ::rejectBroken) }
        // Resolved through [ExportFieldResolver], so a key stored before a column was renamed still
        // finds its field — the same resolution the save path and the brokenness check use.
        val resolved = stored.map { row -> row to ExportFieldResolver.fieldFor(row.fieldKey, offered) }
        val unknown = resolved.filter { (_, field) -> field == null }.map { (row, _) -> row.fieldKey }
        if (unknown.isNotEmpty()) {
            rejectBroken(
                "Export definition ${definition.id} names fields the catalogue no longer knows: " +
                    unknown.joinToString(),
            )
        }

        val columns = resolved.mapNotNull { (row, offering) -> offering?.let { it to row.heading } }
        // The path's whole required set, not the field's own capability: a relation field is only
        // usable by someone who may read every table the query touches to reach it.
        //
        // Keyed by the **resolved** field's current key, never by the stored one: the map holds no
        // legacy keys, so looking one up there would find nothing and `orEmpty()` would then wave a
        // legacy-keyed field straight past its capability check.
        val requirements = subject.capabilityRequirements()
        val refused =
            columns.firstNotNullOfOrNull { (offering, _) ->
                requirements[offering.key]
                    .orEmpty()
                    .firstOrNull { it !in held }
                    ?.let { offering.key to it }
            }
        if (refused != null) {
            throw PosException(
                PosErrorCode.AUTH_FORBIDDEN,
                HttpStatusCode.Forbidden,
                "Field '${refused.first}' requires ${refused.second}",
            )
        }
        requireWithinAggregateCap(columns.map { it.first })
        return columns
    }

    /**
     * The first key among [fieldKeys] that names an aggregate this subject declines to offer, or null.
     *
     * One finder, read by [save] and by [resolveColumns], so the two paths cannot disagree about the
     * same definition — the same reasoning [requireWithinAggregateCap] carries. They differ only in
     * how they refuse: a save is a bad *request* (400), a stored definition that can no longer run is
     * a *broken* one (409), which is what the operator's list already shows brokenness as.
     *
     * Exact key match, with no legacy leg: a legacy key belongs to a renamed database column and
     * `ExportFieldResolver` deliberately does not carry one for aggregates.
     *
     * Asks the subject rather than testing [ExportSubject.offersAggregates] first. There are two
     * suppression rules — the per-subject flag and the per-path monitoring rule — and a shortcut on
     * one of them would wave every key suppressed by the *other* straight through to the unknown-field
     * refusal, which is the wrong sentence and, at save time, no refusal at all.
     * [ExportSubject.suppressedAggregates] is the union of both, stated in one place.
     */
    private fun suppressedAggregateAmong(
        subject: ExportSubject,
        fieldKeys: List<String>,
    ): String? {
        val suppressed = subject.suppressedAggregates.map { it.key }.toSet()
        if (suppressed.isEmpty()) return null
        return fieldKeys.firstOrNull { it in suppressed }
    }

    /**
     * Refuses [fieldKey] as a suppressed aggregate, in the operator's terms rather than the graph's.
     *
     * The sentence names the reason, because "unknown field" would send somebody looking for a bug
     * that is not there: the column is derivable, it is cheap, and it is withheld on purpose.
     */
    private fun rejectSuppressed(
        subject: ExportSubject,
        fieldKey: String,
        reject: (String) -> Nothing,
    ): Nothing =
        reject(
            "'$fieldKey' is a summary figure about a member of staff. The subject '${subject.label}' " +
                "offers no such column, and no other subject does either: per-head performance " +
                "figures are Leistungsdaten and no export summarises figures per person.",
        )

    /**
     * Bounds the per-row cost of one run; see [maxAggregateColumns].
     *
     * Counted over **resolved offerings** rather than the stored or requested keys, so the number in
     * the refusal is the number of subqueries the run would actually have emitted — and so a key
     * stored under a legacy spelling is counted exactly once, as the field it resolves to.
     *
     * One function, two call sites — [save] and [resolveColumns]. A second copy is how a save path
     * and a run path end up disagreeing about the same definition, which is precisely the defect this
     * guard's save-time leg was added to close.
     */
    private fun requireWithinAggregateCap(offerings: List<ExportOffering>) {
        val aggregates = offerings.count { it is ExportAggregateField }
        if (aggregates > maxAggregateColumns) {
            reject(
                "This export selects $aggregates aggregate columns, more than the limit of " +
                    "$maxAggregateColumns. Each one is a separate lookup per exported row. " +
                    "Remove some.",
            )
        }
    }

    /**
     * The to-one hops this run LEFT-joins onto the subject's root, each target table once — and the one
     * place the three join guards are applied.
     *
     * Two reasons a path is needed — a selected column lives on it, or the subject declared it
     * [ExportSubject.alwaysJoined] because a filter reads it. Nothing else is joined: a table nobody
     * asked about costs a LEFT JOIN on every row for no column in the file.
     *
     * Matched on the **field key**, not on the column's table: a table reachable two ways contributes
     * two distinct sets of fields, and only the key says which route a stored definition meant.
     *
     * **Aggregate keys are never passed here.** An aggregate's path is to-many, and joining a to-many
     * path is the row multiplication the whole aggregate design exists to prevent; its hops belong
     * inside the aggregate's correlated subquery or detail query, and nowhere else.
     *
     * A subject's path list holds a path and its own prefixes as separate entries — `supplier` and
     * `supplier → business_partner` share their first hop — so a hop already joined is skipped. That is
     * only sound because the repeated hop is the **same** hop; two different hops into one table are
     * refused first by [requireOneRoutePerTable].
     *
     * `@TestOnlyApi`-public so a test can drive a refusal without assembling resolved columns — and,
     * for the to-many guard, without a to-many field the catalogue will not offer in the first place.
     * The guards are checked before anything is rendered, so the operator gets a sentence naming the
     * problem rather than invalid SQL or a quietly wrong cell.
     */
    @TestOnlyApi
    fun joinSourceFor(
        subject: ExportSubject,
        selectedFieldKeys: List<String>,
    ): List<RelationHop> {
        val selected =
            subject.paths.filter { path ->
                selectedFieldKeys.any { key -> path.fields.any { it.key == key } }
            }
        val needed = subject.alwaysJoined + selected
        requireNoToManyPath(needed)
        requireOneRoutePerTable(needed)
        requireWithinJoinCap(needed)
        return needed.flatMap { it.hops }.distinctBy { it.target }
    }

    /**
     * The second lock on to-many, the first being that [ExportSubject.paths] never offers one.
     *
     * A to-many path joined naively multiplies rows: three partners holding four IBANs between them
     * come out as a seven-row "partner list", every other column duplicated, and nothing in the file
     * says so. The recipient sees a plausible CSV and reconciles against it. To-many belongs to a
     * later slice as a correlated subquery, which leaves the row count untouched.
     *
     * Worth a second lock because [ExportSubject.alwaysJoined] bypasses the first: it is taken
     * straight from `SchemaGraph.pathsFrom`, which returns every path including the to-many ones, so
     * a subject author is one missing filter away from multiplying every run of that subject.
     */
    private fun requireNoToManyPath(paths: List<ExportRelationPath>) {
        val toMany = paths.firstOrNull { it.cardinality == Cardinality.MANY } ?: return
        rejectBroken(
            "Relation '${toMany.key}' can match several rows per record, so joining it would multiply " +
                "the exported rows. It must be aggregated, not joined.",
        )
    }

    /**
     * Refuses two paths that would reach one table by different foreign keys.
     *
     * One FROM clause holds the table once, so [joinSourceFor] would keep one route and drop the other — and the dropped path's columns would then read the surviving route's row. A
     * wrong value in a cell is worse than a refusal, because nothing about the file says it happened.
     *
     * No registered subject can produce this pair today; the check is what keeps that from becoming a
     * silent wrong answer the day one does. The real fix is a table alias per visit, threaded through
     * the join, the column references and the stored key scheme — deliberately out of scope.
     */
    private fun requireOneRoutePerTable(paths: List<ExportRelationPath>) {
        val conflict = ExportRelationPath.tableJoinedTwoWays(paths) ?: return
        rejectBroken(
            "Two relation paths reach '$conflict' by different foreign keys. One export " +
                "cannot join a table twice, so this definition cannot be run.",
        )
    }

    /** Bounds the SQL one click can produce; see [maxJoinedTables]. */
    private fun requireWithinJoinCap(paths: List<ExportRelationPath>) {
        val tables = paths.flatMap { path -> path.hops.map { it.target } }.distinct()
        if (tables.size > maxJoinedTables) {
            reject(
                "This export would join ${tables.size} related tables, more than the limit of " +
                    "$maxJoinedTables. Remove some columns.",
            )
        }
    }

    /**
     * Everything narrowing the rows, ANDed.
     *
     * The shop constraint leads, and is not conditional on anything the operator chose. A subject
     * declaring a [ExportSubject.shopColumn] is always narrowed to the current shop: without it a
     * partner export emits every shop's rows, which looks identical in a single-shop install and is
     * a data leak the moment it is not one.
     *
     * Null — no `WHERE` — is what a subject with no shop column, no base predicate, no bounds and no
     * toggles legitimately reduces to.
     */
    private fun rowFilter(
        definition: ExportDefinitionRecord,
        subject: ExportSubject,
    ): ExportPredicate? =
        allOf(
            buildList {
                subject.shopColumn?.let { add(ExportPredicate.Eq(subject.root, it, currentShop().shopId)) }
                subject.basePredicate?.let { add(it) }
                addAll(dateBounds(definition, subject))
                addAll(togglePredicates(definition, subject))
            },
        )

    /**
     * The order an export's rows come out in: by the subject's [date column][ExportSubject.dateColumn]
     * ascending — the column the Zeitraum filters, so the file reads chronologically — then by the
     * root's id as a tiebreak, so rows sharing a timestamp (or a subject with no date at all) still
     * come out in one stable order. Without an `ORDER BY` the database returns whatever its plan
     * yields, which differs between runs and is why the QA pass found the rows "not ordered by date".
     *
     * The date sorts NULL last, Postgres's ascending order, spelled out so SQLite (NULL first) agrees.
     */
    private fun rowOrder(subject: ExportSubject): List<OrderItem> =
        buildList {
            subject.dateColumn?.let { add(OrderItem(subject.root, it, nullsLast = true)) }
            val root = checkNotNull(ExportTableRegistry.entryFor(subject.root)) { "Subject root '${subject.root}' is not registered" }
            add(OrderItem(subject.root, root.idColumn, nullsLast = false))
        }

    /**
     * The date range, for whichever bounds are set.
     *
     * Inclusive at both ends: an operator asking for "bis 31.12." means the 31st is in. Silently
     * dropped when the subject has no date column — [requireDateFilterApplies] already refused
     * storing bounds against such a subject, so reaching here means the catalogue changed under a
     * definition saved when it did have one.
     */
    private fun dateBounds(
        definition: ExportDefinitionRecord,
        subject: ExportSubject,
    ): List<ExportPredicate> {
        val dateColumn = subject.dateColumn ?: return emptyList()
        return bounds(subject.root, dateColumn, definition.dateFrom, definition.dateTo)
    }

    /**
     * The predicate behind each toggle the operator switched on.
     *
     * A stored toggle key the catalogue no longer knows is refused, not skipped. Skipping it would
     * widen the export — "Nur aktive" quietly becoming "alle" is precisely the kind of change an
     * operator cannot see in the file they receive.
     */
    private fun togglePredicates(
        definition: ExportDefinitionRecord,
        subject: ExportSubject,
    ): List<ExportPredicate> {
        val enabled = definition.enabledToggles?.let { Json.decodeFromString<List<String>>(it) } ?: emptyList()
        return enabled.map { key ->
            val toggle =
                subject.toggles.firstOrNull { it.key == key }
                    ?: rejectBroken(
                        "Export definition ${definition.id} enables a filter the catalogue no longer knows: '$key'",
                    )
            toggle.predicate
        }
    }

    /** The heading row, then one row per record, in the same column order by construction. */
    @OptIn(TestOnlyApi::class)
    private fun writeCsv(
        columns: List<ResolvedColumn>,
        rows: List<List<Any?>>,
    ): ByteArray {
        val writer = SpreadsheetCsvWriter()
        // Headings are [CsvValue.Text] and therefore formula-guarded: an operator typed them, and
        // operator-entered text is exactly what the guard is for, heading row or not.
        writer.writeRow(columns.map { CsvValue.Text(it.heading) })
        rows.forEach { row ->
            // One cell per column, rendered by its declared type. An aggregate that matched no related
            // row arrives as `0` from a `count(*)` and NULL — and so a blank cell — from every other
            // reduction, which is the distinction between "no invoices" and "invoices totalling
            // nothing" and must not be coalesced away.
            writer.writeRow(columns.zip(row) { column, value -> renderCell(column.offering.type, value) })
        }
        return writer.toByteArray()
    }

    /**
     * One database value as one CSV cell, decided by the field's declared type.
     *
     * `internal` so the money case can be proven directly: no catalogue subject carries a
     * [ExportFieldType.MONEY] field yet, and the rule it encodes — a negative amount must reach
     * Excel unguarded, or the column will not sum — is worth a test before the first one arrives.
     *
     * Null becomes an empty cell, never the string "null".
     */
    @TestOnlyApi
    fun renderCell(
        type: ExportFieldType,
        value: Any?,
    ): CsvValue {
        if (value == null) return CsvValue.Text("")
        return when (type) {
            ExportFieldType.TEXT -> CsvValue.Text(value.toString())
            ExportFieldType.DATE -> CsvValue.Text(renderDate(value))
            ExportFieldType.BOOLEAN -> CsvValue.Text(if (value == true) "Ja" else "Nein")
            // Numeric, so the formula guard is skipped — see CsvValue.Numeric.
            ExportFieldType.MONEY -> CsvValue.Numeric(renderMoney(value))
            ExportFieldType.NUMBER -> CsvValue.Numeric(renderNumber(value))
        }
    }

    /**
     * ISO `yyyy-MM-dd` — the date only, whatever precision the column carries.
     *
     * A time of day in a spreadsheet column of dates is noise the recipient then has to strip. A date
     * read as text is `2026-09-01T10:15:00.000000` on SQLite and `2026-09-01 10:15:00` on Postgres,
     * and kotlinx and `java.time` date-times print as `2026-09-01T10:15`, so cutting at the `T` or
     * the space is the one rule that covers every date-ish column a subject can declare.
     */
    private fun renderDate(value: Any): String =
        when (value) {
            is LocalDateTime -> value.date.toString()
            is LocalDate -> value.toString()
            else -> value.toString().substringBefore('T').substringBefore(' ')
        }

    /**
     * An amount, scale 2, with a **decimal comma**.
     *
     * German Excel reads `1234,56` as a number and `1234.56` as text — a column of amounts that will
     * not sum is a defect the recipient discovers weeks later, in their own totals.
     *
     * A `Double` is refused rather than converted. Money never travels through binary floating point
     * in this codebase (see `platform/money/README.md`), and a `MONEY` field declared over a float column is a
     * catalogue mistake to be fixed there, not rounded over here.
     */
    private fun renderMoney(value: Any): String {
        val amount =
            value as? BigDecimal
                ?: error("A MONEY export field must read a decimal column, but got ${value::class.simpleName}")
        return amount.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',')
    }

    /**
     * A non-money number, with the same decimal comma and its own scale left alone — a quantity of
     * `2.5` is not `2,50`.
     *
     * A `Double` goes through `BigDecimal`'s **string** constructor, never `BigDecimal(double)`,
     * which would render 0.1 as 0.1000000000000000055511151231257827.
     */
    private fun renderNumber(value: Any): String =
        when (value) {
            is BigDecimal -> value.toPlainString().replace('.', ',')
            is Double, is Float -> BigDecimal(value.toString()).toPlainString().replace('.', ',')
            else -> value.toString()
        }

    /**
     * A file name derived from the definition's own name, so an operator running three exports can
     * tell the downloads apart.
     *
     * Sanitising, in order: German umlauts transliterated (`ä` → `ae`, `ß` → `ss`) so they survive
     * as letters rather than as underscores; every remaining non-ASCII-alphanumeric character
     * replaced with `_`; runs of `_` collapsed and trimmed; capped at 60 characters; an empty result
     * falling back to `Export`.
     *
     * The last rule is not cosmetic: the name **must not begin `EXTF`**. That prefix is DATEV's, and
     * every DATEV export this system writes carries it. A custom extract an operator assembled is not
     * a DATEV file, and a file name is all the tax advisor's importer has to tell them apart.
     */
    @TestOnlyApi
    fun fileNameFor(name: String): String {
        val transliterated =
            name
                .replace("ä", "ae")
                .replace("ö", "oe")
                .replace("ü", "ue")
                .replace("Ä", "Ae")
                .replace("Ö", "Oe")
                .replace("Ü", "Ue")
                .replace("ß", "ss")
        val ascii = transliterated.map { if (it.code < 128 && it.isLetterOrDigit()) it else '_' }.joinToString("")
        val base =
            ascii
                .replace(Regex("_+"), "_")
                .trim('_')
                .take(60)
                .trim('_')
                .ifEmpty { "Export" }
        val guarded = if (base.uppercase().startsWith("EXTF")) "Export_$base" else base
        return "$guarded.csv"
    }

    /**
     * A definition today's catalogue cannot run.
     *
     * Its own status, not [PosErrorCode.INVALID_REQUEST]: the request was fine, the stored definition
     * is not, and the operator's fix is to edit or delete it rather than to resend anything.
     */
    private fun rejectBroken(message: String): Nothing = throw PosException(PosErrorCode.INVALID_REQUEST, HttpStatusCode.Conflict, message)

    /**
     * The server-side half of the field guard.
     *
     * Checks the field's whole requirement — every table the query would touch to reach it — through
     * [ExportSubject.capabilityRequirements], the same lookup [resolveColumns] reads.
     *
     * A well-behaved client only offers what [catalogue] returned, so neither of these rejections
     * should ever be seen by an honest caller. That is exactly why they are here: the client's
     * filtering decides what is *offered*, and only this decides what is *accepted*.
     */
    private fun requireUsable(
        fieldKey: String,
        subject: ExportSubject,
        held: Set<Capability>,
    ) {
        // Same resolution and same lookup the run path uses, so save-time and run-time cannot
        // disagree about a field — including one named by its legacy key.
        val required =
            ExportFieldResolver.requirementsFor(fieldKey, subject.allOfferings, subject.capabilityRequirements())
                ?: reject("Unknown field '$fieldKey' for subject '${subject.key}'")
        val missing = required.firstOrNull { it !in held }
        if (missing != null) {
            reject("Field '$fieldKey' requires $missing")
        }
    }

    /**
     * Two columns may not claim the same slot.
     *
     * A definition is saved so the same extract comes out the same way next month; that is the whole
     * reason it exists rather than being re-picked each time. Two fields at one position leave the
     * column order to whatever the database returns, which is the defect
     * the old DAO `fields` KDoc warned about — only arriving from the client instead of from the
     * database, so sorting on read cannot save us.
     *
     * Distinct, not contiguous and not zero-based: a client sending 0/2/5 has expressed an
     * unambiguous order, and there is nothing wrong with it to refuse.
     */
    private fun requireDistinctPositions(fields: List<CustomExportDto.DefinitionFieldDto>) {
        val duplicates =
            fields
                .groupBy { it.position }
                .filterValues { it.size > 1 }
                .keys
                .sorted()
        if (duplicates.isNotEmpty()) {
            reject("Two fields share a position: ${duplicates.joinToString()}")
        }
    }

    /**
     * A date range is only meaningful against a subject that has a date to range over.
     *
     * Storing one on a subject with no `dateColumn` would not merely do nothing — it would render in
     * the definition and read to the operator as though the export *were* date-filtered, which is the
     * failure mode this feature is trying to remove rather than introduce.
     *
     * `internal` rather than private so the test can reach it: every subject in the catalogue today
     * has a date column, so there is no request that can drive this branch through [save], and a
     * guard that only exists for the second subject is exactly the one worth proving before it
     * arrives.
     */
    @TestOnlyApi
    fun requireDateFilterApplies(
        subject: ExportSubject,
        dateFrom: String?,
        dateTo: String?,
    ) {
        val bounded = !dateFrom.isNullOrBlank() || !dateTo.isNullOrBlank()
        if (bounded && subject.dateColumn == null) {
            reject("Subject '${subject.key}' has no date column, so a date range cannot apply to it")
        }
    }

    /**
     * The shop a new definition is filed under.
     *
     * Single-shop assumption, stated rather than hidden, and taken from the same place
     * `SupplierRepositoryImpl.create` takes it. Multi-shop work must pass a shop in explicitly:
     * an arbitrary `first()` over several shops would file a definition under the wrong one.
     */
    private fun currentShop(): ShopInfoRecord =
        shops.first()
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "No shop is configured, so an export definition has nothing to belong to",
            )

    /** ISO-8601 in, `LocalDateTime` out. A bound we cannot read is a bad request, not a null bound. */
    private fun parseBound(
        raw: String?,
        field: String,
    ): LocalDateTime? {
        val value = raw?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { LocalDateTime.parse(value) }
            .getOrElse { reject("$field is not an ISO-8601 date-time: '$value'") }
    }

    private fun definitionNotFound(id: Long) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Export definition $id not found",
        )

    /** Nothing after this returns, which is what lets the call sites read as expressions. */
    private fun reject(message: String): Nothing = throw PosException(PosErrorCode.INVALID_REQUEST, HttpStatusCode.BadRequest, message)

    /**
     * Reads the definition and decides, against today's catalogue, whether it can still be run.
     *
     * Field keys are only checked when the subject itself resolved: if the subject is gone there is
     * nothing to check them against, and listing every field key as "unknown" would be noise on top
     * of the one fact that matters.
     */
    private fun ExportDefinitionRecord.toDto(): CustomExportDto.DefinitionDto {
        val subject = ExportCatalogue.subject(subjectKey)
        // The record's fields are in position order: the column order is the export.
        val storedFields = fields
        val unknownKeys =
            buildList {
                if (subject == null) {
                    add(subjectKey)
                } else {
                    // `allOfferings`: a stored aggregate is a perfectly runnable definition, and
                    // reporting it as broken in the operator's list is a lie they would act on by
                    // deleting an export that works.
                    val offered = subject.allOfferings
                    storedFields
                        // Resolved, not compared: a definition on a legacy key runs perfectly, and
                        // reporting it as broken in the operator's list would be a lie they act on.
                        .filter { stored -> ExportFieldResolver.fieldFor(stored.fieldKey, offered) == null }
                        .forEach { add(it.fieldKey) }
                }
            }
        return CustomExportDto.DefinitionDto(
            id = id,
            name = name,
            subjectKey = subjectKey,
            fields =
                storedFields.map {
                    CustomExportDto.DefinitionFieldDto(
                        fieldKey = it.fieldKey,
                        position = it.position,
                        heading = it.heading,
                    )
                },
            dateFrom = dateFrom?.toString(),
            dateTo = dateTo?.toString(),
            enabledToggles = enabledToggles?.let { Json.decodeFromString<List<String>>(it) } ?: emptyList(),
            isBroken = unknownKeys.isNotEmpty(),
            unknownKeys = unknownKeys,
        )
    }

    companion object {
        /**
         * Production's row cap.
         *
         * A hundred thousand rows of a wide subject is already a file no spreadsheet opens
         * comfortably; well past it we are only choosing how the server runs out of heap.
         */
        const val DEFAULT_ROW_CAP = 100_000

        /**
         * Production's join cap.
         *
         * Comfortably above anything today's two subjects can reach at depth 2, and low enough that a
         * registry grown to dozens of tables cannot quietly produce a join nobody has ever read.
         */
        const val DEFAULT_MAX_JOINED_TABLES = 8

        /**
         * Production's aggregate-column cap.
         *
         * Five correlated subqueries against [DEFAULT_ROW_CAP] rows is already half a million of them;
         * a creditor overview wanting more than five aggregated figures is asking for a report, not a
         * column list.
         */
        const val DEFAULT_MAX_AGGREGATE_COLUMNS = 5
    }
}
