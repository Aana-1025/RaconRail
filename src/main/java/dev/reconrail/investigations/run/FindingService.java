package dev.reconrail.investigations.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.reconrail.access.AppPrincipal;
import dev.reconrail.evidence.codec.StrictJson;
import dev.reconrail.evidence.intake.InputReviewService;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.MultiValueMap;

@Service
@Profile("auth")
final class FindingService {
    enum Classification { CONSISTENT, DISCREPANCY, MORE_EVIDENCE_NEEDED, UNSUPPORTED, AMBIGUOUS }
    private static final List<String> RULES = List.of("DOM-F-001", "DOM-F-002", "DOM-F-003");
    private static final List<String> SUBJECTS = List.of("PAYMENT_INTENT", "CHARGE", "ORDER");
    private static final String COLUMNS = "f.finding_id,f.rule_id,f.classification,f.subject_kind,f.subject_id,"
            + "f.explanation_code,(f.safe_values->'qualifiers')::text";
    private static final String SCOPE = """
            FROM rr.finding f
            JOIN rr.publication p USING (workspace_id,case_id,run_id,attempt_no)
            JOIN rr.output_manifest m USING (workspace_id,case_id,run_id,attempt_no)
            WHERE f.workspace_id=? AND f.case_id=? AND f.run_id=? AND f.attempt_no=? AND m.sealed
            """;

    record Item(UUID id, String ruleId, Classification classification, String subjectKind,
                String subjectId, String explanationCode, List<String> qualifiers) {}
    record Page(List<Item> items, @JsonInclude(JsonInclude.Include.NON_NULL) String nextCursor) {}
    record Ref(String artifactRole, int recordIndex, String fieldPointer) {}
    record RuleContext(UUID inputVersionId, String rulesVersion, String currencyVersion, String normalizerVersion,
                       String configDigest, Instant referenceAt, Map<String, Object> config) {}
    record Detail(UUID id, String ruleId, Classification classification, String subjectKind,
                  String subjectId, String explanationCode, List<String> qualifiers, List<Ref> sourceRefs,
                  Map<String, Object> observedValues, List<InputReviewService.RecordView> sourceRecords,
                  RuleContext ruleContext) {}
    private record Published(long caseGeneration, long attempt, RuleContext context) {}
    private record FindingRow(Item item, List<Ref> refs, Map<String, Object> observedValues) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final FindingCursor cursors;
    private final InputReviewService inputs;

    FindingService(@Qualifier("accessJdbc") JdbcTemplate jdbc,
                   @Qualifier("accessTransactions") PlatformTransactionManager manager,
                   Clock clock, InputReviewService inputs) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
        this.cursors = new FindingCursor(clock);
        this.inputs = inputs;
    }

    Page list(AppPrincipal p, UUID caseId, UUID runId, MultiValueMap<String, String> query) {
        return transaction.execute(status -> {
            Published published = requirePublished(p, caseId, runId);
            for (var entry : query.entrySet()) {
                if (!List.of("pageSize", "cursor", "classification", "ruleId", "subjectKind").contains(entry.getKey())
                        || entry.getValue().size() != 1) throw RunProblem.malformed();
            }
            String pageSize = query.getFirst("pageSize");
            if (pageSize != null && !pageSize.matches("[1-9]|[1-4][0-9]|50")) throw RunProblem.malformed();
            int size = pageSize == null ? 50 : Integer.parseInt(pageSize);
            String classification = query.getFirst("classification");
            String rule = query.getFirst("ruleId");
            String subject = query.getFirst("subjectKind");
            if (classification != null && java.util.Arrays.stream(Classification.values())
                    .noneMatch(value -> value.name().equals(classification))) throw RunProblem.malformed();
            if ((rule != null && !RULES.contains(rule)) || (subject != null && !SUBJECTS.contains(subject))) {
                throw RunProblem.malformed();
            }
            String scope = p.accountId() + ":" + p.generation() + ":" + p.workspaceId() + ":" + caseId + ":"
                    + published.caseGeneration() + ":" + runId + ":" + published.attempt() + ":" + size + ":"
                    + classification + ":" + rule + ":" + subject;
            var args = new ArrayList<Object>(List.of(p.workspaceId(), caseId, runId, published.attempt()));
            var sql = new StringBuilder("SELECT " + COLUMNS + " " + SCOPE);
            filter(sql, args, "f.classification", classification);
            filter(sql, args, "f.rule_id", rule);
            filter(sql, args, "f.subject_kind", subject);
            String cursor = query.getFirst("cursor");
            if (cursor != null) {
                var position = cursors.decode(scope, cursor);
                sql.append(" AND (f.classification COLLATE \"C\", f.finding_id) > (?,?)");
                args.add(position.classification().name());
                args.add(position.id());
            }
            sql.append(" ORDER BY f.classification COLLATE \"C\",f.finding_id LIMIT ?");
            args.add(size + 1);
            List<Item> rows = jdbc.query(sql.toString(), (row, index) -> item(row), args.toArray());
            if (rows.size() <= size) return new Page(List.copyOf(rows), null);
            List<Item> page = List.copyOf(rows.subList(0, size));
            Item last = page.getLast();
            return new Page(page, cursors.encode(scope, new FindingCursor.Position(last.classification(), last.id())));
        });
    }

    Detail detail(AppPrincipal p, UUID caseId, UUID runId, UUID findingId) {
        return transaction.execute(status -> {
            Published published = requirePublished(p, caseId, runId);
            var rows = jdbc.query("SELECT " + COLUMNS
                            + ",f.source_refs::text,(f.safe_values->'observedValues')::text " + SCOPE
                            + " AND f.finding_id=?",
                    (row, index) -> new FindingRow(item(row), refs(row.getString(8)), object(row.getString(9))),
                    p.workspaceId(), caseId, runId, published.attempt(), findingId);
            if (rows.size() != 1) throw RunProblem.notFound();
            FindingRow row = rows.getFirst();
            Map<String, List<Integer>> sources = new LinkedHashMap<>();
            for (Ref ref : row.refs()) {
                sources.computeIfAbsent(ref.artifactRole(), role -> new ArrayList<>()).add(ref.recordIndex());
            }
            var records = inputs.referencedRecords(p, caseId, published.context().inputVersionId(), sources);
            Item item = row.item();
            return new Detail(item.id(), item.ruleId(), item.classification(), item.subjectKind(), item.subjectId(),
                    item.explanationCode(), item.qualifiers(), row.refs(), row.observedValues(), records, published.context());
        });
    }

    private Published requirePublished(AppPrincipal p, UUID caseId, UUID runId) {
        jdbc.execute("SET LOCAL lock_timeout='250ms'");
        jdbc.execute("SET LOCAL statement_timeout='2s'");
        jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");
        jdbc.execute("SET LOCAL TIME ZONE 'UTC'");
        jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)", String.class, p.workspaceId().toString());
        if (jdbc.queryForList("""
                SELECT a.account_id FROM rr.account a JOIN rr.workspace w USING (account_id)
                WHERE w.workspace_id=? AND a.account_id=? AND a.generation=? AND a.state='ACTIVE'
                FOR SHARE OF a
                """, p.workspaceId(), p.accountId(), p.generation()).size() != 1) throw RunProblem.notFound();
        var cases = jdbc.queryForList("""
                SELECT generation FROM rr.case_record
                WHERE workspace_id=? AND case_id=? AND state IN ('ACTIVE','ARCHIVED') FOR SHARE
                """, Long.class, p.workspaceId(), caseId);
        if (cases.size() != 1) throw RunProblem.notFound();
        var runs = jdbc.query("""
                SELECT r.operational_phase,p.attempt_no,r.input_id,r.rule_version,r.currency_version,
                       r.normalizer_version,encode(r.config_digest,'hex'),r.reference_at,r.config::text
                FROM rr.analysis_run r LEFT JOIN rr.publication p USING (workspace_id,case_id,run_id)
                WHERE r.workspace_id=? AND r.case_id=? AND r.run_id=?
                """, (row, index) -> {
            String phase = row.getString(1);
            if ("SUPPRESSED".equals(phase)) throw RunProblem.notFound();
            if (!"PUBLISHED".equals(phase)) throw new RunProblem(409, "result_not_published");
            Long attempt = row.getObject(2, Long.class);
            if (attempt == null) throw RunProblem.unavailable();
            return new Published(cases.getFirst(), attempt, new RuleContext(row.getObject(3, UUID.class),
                    row.getString(4), row.getString(5), row.getString(6), row.getString(7),
                    row.getTimestamp(8).toInstant(), object(row.getString(9))));
        }, p.workspaceId(), caseId, runId);
        if (runs.size() != 1) throw RunProblem.notFound();
        return runs.getFirst();
    }

    private static void filter(StringBuilder sql, List<Object> args, String column, String value) {
        if (value == null) return;
        sql.append(" AND ").append(column).append("=?");
        args.add(value);
    }

    private static Item item(ResultSet row) throws SQLException {
        var qualifiers = array(row.getString(7)).stream().map(String.class::cast).toList();
        return new Item(row.getObject(1, UUID.class), row.getString(2), Classification.valueOf(row.getString(3)),
                row.getString(4), row.getString(5), row.getString(6), qualifiers);
    }

    private static List<Ref> refs(String json) {
        return array(json).stream().map(StrictJson::object).map(value ->
                new Ref((String) value.get("artifactRole"), ((BigInteger) value.get("recordIndex")).intValueExact(),
                        (String) value.get("fieldPointer"))).toList();
    }

    private static List<?> array(String json) {
        return (List<?>) StrictJson.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> object(String json) {
        return StrictJson.object(StrictJson.parse(json.getBytes(StandardCharsets.UTF_8)));
    }
}
