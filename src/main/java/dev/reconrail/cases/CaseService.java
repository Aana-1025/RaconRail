package dev.reconrail.cases;

import dev.reconrail.access.AppPrincipal;
import dev.reconrail.lifecycle.AuthorityScope;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import java.io.IOException;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("auth")
final class CaseService {
    record Namespaces(Map<String,Object> provider, Map<String,Object> application) {}
    record View(String id, String title, Map<String,Object> purposeContext, Namespaces namespaces,
                String state, String generation, Instant createdAt, Instant updatedAt, long revision) {
        String etag(){return "\"case-"+id+"-"+revision+"\"";}
    }
    record Page(List<View> items, @JsonInclude(JsonInclude.Include.NON_NULL) String nextCursor) {}
    record Created(View view, boolean replay) {}
    record Patched(View view, boolean replay) {}
    record Command(String state,String effectKind,String effectId) {}
    record Usage(String quotaBytes, String usedBytes, String reservedBytes, String availableBytes,
                 String accountingVersion, Instant observedAt) {}

    private static final long WORKSPACE_LIMIT=524_288_000L;
    private static final String PATCH_CASE = "PATCH_CASE";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final CaseCursor cursors;
    private final IoGate gate;
    private final JdbcAuthorityProbe authority;

    CaseService(JdbcTemplate jdbc, PlatformTransactionManager manager, Clock clock, IoGate gate) {
        this.jdbc=jdbc;this.clock=clock;this.cursors=new CaseCursor(clock);this.transaction=new TransactionTemplate(manager);this.transaction.setTimeout(5);
        this.gate=gate;this.authority=new JdbcAuthorityProbe(jdbc,manager);
    }

    Created create(AppPrincipal principal,String key,CaseJson.Create input) {
        commandKey(key);byte[] fingerprint=CaseFingerprint.create(principal,input);
        try {
            return gate.transaction(AuthorityScope.account(principal.accountId(),principal.generation()),
                ()->transaction.execute(status->createTx(principal,key,input,fingerprint)));
        } catch (IoGate.AuthorityDeniedException | IoGate.AdmissionTimeoutException denied) {
            throw CaseProblem.unavailable();
        }
    }

    private Created createTx(AppPrincipal principal,String key,CaseJson.Create input,byte[] fingerprint) {
        limits();setWorkspace(principal.workspaceId());
        UUID caseId=UUID.randomUUID();Instant now=clock.instant().truncatedTo(ChronoUnit.MICROS);
        int inserted=jdbc.update("INSERT INTO rr.command_effect(account_id,account_generation,action,client_key,fingerprint_version,fingerprint,effect_id,effect_kind,outcome_code,created_at) VALUES(?,?,'CREATE_CASE',?,?,?,?, 'CASE','CREATED',?) ON CONFLICT(account_id,account_generation,action,client_key) DO NOTHING",
            principal.accountId(),principal.generation(),key,CaseFingerprint.VERSION,fingerprint,caseId,Timestamp.from(now));
        if(inserted==0){var existing=effect(principal,"CREATE_CASE",key);if(existing.size()!=1)throw CaseProblem.unavailable();return existing(principal,fingerprint,existing.getFirst());}
        requireActiveLocked(principal);
        var workspace=jdbc.queryForMap("SELECT used_bytes,reserved_bytes FROM rr.workspace WHERE workspace_id=? AND account_id=? FOR UPDATE",principal.workspaceId(),principal.accountId());
        long caseBytes=CaseAccounting.caseRow(principal.workspaceId(),caseId,input.title(),input.purposeContext(),input.providerNamespace(),input.appNamespace(),now);
        long commandBytes=CaseAccounting.commandRow(principal.accountId(),principal.generation(),key,fingerprint,caseId,now);
        long charge=Math.addExact(caseBytes,commandBytes),used=((Number)workspace.get("used_bytes")).longValue(),reserved=((Number)workspace.get("reserved_bytes")).longValue();
        if(charge>WORKSPACE_LIMIT-used-reserved)throw CaseProblem.quota();
        jdbc.update("INSERT INTO rr.case_record(workspace_id,case_id,state,generation,title,purpose_context,provider_namespace,app_namespace,created_at,updated_at,row_version) VALUES(?,?,'ACTIVE',1,?,?::jsonb,?::jsonb,?::jsonb,?,?,1)",
            principal.workspaceId(),caseId,input.title(),CaseJson.canonicalJson(input.purposeContext()),CaseJson.canonicalJson(input.providerNamespace()),CaseJson.canonicalJson(input.appNamespace()),Timestamp.from(now),Timestamp.from(now));
        allocation(principal.workspaceId(),caseId,UUID.randomUUID(),"CASE",caseId,caseBytes,now);
        allocation(principal.workspaceId(),caseId,UUID.randomUUID(),"COMMAND_EFFECT",caseId,commandBytes,now);
        if(jdbc.update("UPDATE rr.workspace SET used_bytes=used_bytes+?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND account_id=?",charge,Timestamp.from(now),principal.workspaceId(),principal.accountId())!=1)throw CaseProblem.unavailable();
        return new Created(readCase(principal,caseId),false);
    }

    private Created reconcileTx(AppPrincipal principal,String key,byte[] fingerprint) {
        limits();setWorkspace(principal.workspaceId());var rows=effect(principal,"CREATE_CASE",key);if(rows.size()!=1)throw CaseProblem.unavailable();return existing(principal,fingerprint,rows.getFirst());
    }

    private Created existing(AppPrincipal principal,byte[] fingerprint,Map<String,Object> row) {
        requireActiveLocked(principal);
        if(!CaseFingerprint.VERSION.equals(row.get("fingerprint_version"))||!MessageDigest.isEqual(fingerprint,(byte[])row.get("fingerprint"))||!"CASE".equals(row.get("effect_kind")))throw CaseProblem.conflict();
        return new Created(readCase(principal,(UUID)row.get("effect_id")),true);
    }

    Page list(AppPrincipal principal,String state,int pageSize,String cursor) {
        if(!Set.of("ACTIVE","ARCHIVED").contains(state)||pageSize<1||pageSize>50)throw CaseProblem.malformed();
        CaseCursor.Position position=cursor==null?null:cursors.decode(cursor,principal,state,pageSize);
        return transaction.execute(status->{limits();setWorkspace(principal.workspaceId());
            requireActiveRead(principal);
            List<Object> args=new ArrayList<>(List.of(principal.workspaceId(),principal.accountId(),principal.generation(),state));
            String after="";if(position!=null){after=" AND (c.created_at,c.case_id)<(?,?)";args.add(Timestamp.from(position.createdAt()));args.add(position.caseId());}
            args.add(pageSize+1);
            String sql="SELECT c.case_id,c.title,c.purpose_context::text,c.provider_namespace::text,c.app_namespace::text,c.state,c.generation,c.created_at,c.updated_at,c.row_version FROM rr.case_record c JOIN rr.workspace w ON w.workspace_id=c.workspace_id JOIN rr.account a ON a.account_id=w.account_id WHERE c.workspace_id=? AND a.account_id=? AND a.generation=? AND a.state='ACTIVE' AND c.state=?"+after+" ORDER BY c.created_at DESC,c.case_id DESC LIMIT ?";
            List<View> values=jdbc.query(sql,(rs,n)->view(rs),args.toArray());boolean more=values.size()>pageSize;if(more)values=new ArrayList<>(values.subList(0,pageSize));
            String next=null;if(more){View last=values.getLast();next=cursors.encode(principal,state,pageSize,new CaseCursor.Position(last.createdAt(),UUID.fromString(last.id())));}
            return new Page(List.copyOf(values),next);
        });
    }

    View detail(AppPrincipal principal,UUID caseId) {
        return transaction.execute(status->{limits();setWorkspace(principal.workspaceId());requireActiveRead(principal);return readCase(principal,caseId);});
    }

    Patched patch(AppPrincipal principal, UUID caseId, String key, List<String> tags, byte[] body) {
        try {
            var scope=authority.ownedCase(principal.accountId(),principal.generation(),principal.workspaceId(),caseId);
            return gate.transaction(scope,()->transaction.execute(status ->
                patchTx(principal, caseId, scope.resourceGeneration(), key, tags, body)));
        } catch (JdbcAuthorityProbe.NotCurrent stale) {
            throw CaseProblem.notFound();
        } catch (DataAccessException | TransactionException | IOException |
                 IoGate.AuthorityDeniedException | IoGate.AdmissionTimeoutException failure) {
            throw CaseProblem.unavailable();
        }
    }

    private Patched patchTx(AppPrincipal principal, UUID caseId, long expectedGeneration, String key, List<String> tags, byte[] body) {
        limits();
        setWorkspace(principal.workspaceId());
        var scoped = readCase(principal, caseId);
        if (Long.parseLong(scoped.generation())!=expectedGeneration) throw CaseProblem.notFound();
        if (tags.isEmpty()) throw CaseProblem.precondition();
        if (tags.size() != 1 || !tags.getFirst().matches("\"[A-Za-z0-9_-]+\"")) throw CaseProblem.malformed();
        String tag = tags.getFirst();
        commandKey(key);
        var patch = CaseJson.patch(body);
        long generation = Long.parseLong(scoped.generation());
        byte[] fingerprint = CaseFingerprint.patch(principal, caseId, generation, tag, patch);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        int inserted = jdbc.update("""
            INSERT INTO rr.command_effect(account_id, account_generation, action, client_key, fingerprint_version,
              fingerprint, effect_id, effect_kind, outcome_code, created_at)
            VALUES (?, ?, 'PATCH_CASE', ?, ?, ?, ?, 'CASE', 'UPDATED', ?)
            ON CONFLICT(account_id, account_generation, action, client_key) DO NOTHING
            """, principal.accountId(), principal.generation(), key, CaseFingerprint.VERSION, fingerprint,
            caseId, Timestamp.from(now));
        if (inserted == 0) {
            requireActiveRead(principal);
            var current = readCase(principal, caseId);
            if (!current.generation().equals(scoped.generation())) throw CaseProblem.notFound();
            var rows = effect(principal, PATCH_CASE, key);
            if (rows.size() != 1) throw CaseProblem.unavailable();
            var receipt = rows.getFirst();
            if (!caseId.equals(receipt.get("effect_id")) || !"CASE".equals(receipt.get("effect_kind"))
                || !CaseFingerprint.VERSION.equals(receipt.get("fingerprint_version"))
                || !MessageDigest.isEqual(fingerprint, (byte[]) receipt.get("fingerprint"))) throw CaseProblem.conflict();
            return new Patched(current, true);
        }

        // The command insert takes a foreign-key key-share lock on the account.
        // A non-key update lock serializes authority changes without upgrading that lock to FOR UPDATE.
        var active = jdbc.queryForList("""
            SELECT account_id FROM rr.account
            WHERE account_id=? AND generation=? AND state='ACTIVE' FOR NO KEY UPDATE
            """, principal.accountId(), principal.generation());
        if (active.size() != 1) throw CaseProblem.notFound();
        var workspace = jdbc.queryForMap("""
            SELECT used_bytes, reserved_bytes FROM rr.workspace WHERE workspace_id=? AND account_id=? FOR UPDATE
            """, principal.workspaceId(), principal.accountId());
        var locked = jdbc.queryForList("""
            SELECT purpose_context IS NULL AS missing_purpose FROM rr.case_record
            WHERE workspace_id=? AND case_id=? AND generation=? AND state IN ('ACTIVE','ARCHIVED') FOR UPDATE
            """, principal.workspaceId(), caseId, generation);
        if (locked.size() != 1) throw CaseProblem.notFound();
        var current = readCase(principal, caseId);
        if (!tag.equals(current.etag())) throw CaseProblem.stale();
        String state = patch.state() == null ? current.state() : patch.state();
        if ("ARCHIVED".equals(current.state()) && "ARCHIVED".equals(state)) throw CaseProblem.inactive();
        if ("ACTIVE".equals(current.state()) && "ARCHIVED".equals(state) && busy(principal.workspaceId(), caseId))
            throw CaseProblem.busy();

        var oldPurpose = Boolean.TRUE.equals(locked.getFirst().get("missing_purpose")) ? null : current.purposeContext();
        var purpose = patch.purposeContext() == null ? oldPurpose : patch.purposeContext();
        String title = patch.hasTitle() ? patch.title() : current.title();
        updateCaseAccounting(principal, caseId, generation, current, state, title, oldPurpose, purpose,
            key, fingerprint, now, workspace);
        if (jdbc.update("""
            UPDATE rr.case_record SET title=?, purpose_context=?::jsonb, state=?, updated_at=?, row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND generation=? AND row_version=?
            """, title, purpose == null ? null : CaseJson.canonicalJson(purpose), state, Timestamp.from(now),
            principal.workspaceId(), caseId, generation, current.revision()) != 1) throw CaseProblem.unavailable();
        return new Patched(readCase(principal, caseId), false);
    }

    private boolean busy(UUID workspace, UUID caseId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM rr.intake WHERE workspace_id=? AND case_id=?
                AND (slot_held OR state IN ('RECEIVING','VALIDATION_PENDING','VALIDATING','VALIDATED')))
                OR EXISTS (SELECT 1 FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND terminal_at IS NULL)
                OR EXISTS (SELECT 1 FROM rr.case_execution_slot WHERE workspace_id=? AND case_id=? AND owner_run_id IS NOT NULL)
            """, Boolean.class, workspace, caseId, workspace, caseId, workspace, caseId));
    }

    private void updateCaseAccounting(AppPrincipal principal, UUID caseId, long generation, View current,
            String state, String title, Map<String, Object> oldPurpose, Map<String, Object> purpose,
            String key, byte[] fingerprint, Instant now, Map<String, Object> workspace) {
        UUID workspaceId = principal.workspaceId();
        var namespaces = current.namespaces();
        long previous = CaseAccounting.caseRow(workspaceId, caseId, current.state(), generation, current.title(),
            oldPurpose, namespaces.provider(), namespaces.application(), current.createdAt(), current.updatedAt());
        long updated = CaseAccounting.caseRow(workspaceId, caseId, state, generation, title, purpose,
            namespaces.provider(), namespaces.application(), current.createdAt(), now);
        long receipt = CaseAccounting.commandRow(principal.accountId(), principal.generation(), PATCH_CASE, key,
            fingerprint, caseId, "UPDATED", now);
        long delta = updated - previous + receipt;
        long used = ((Number) workspace.get("used_bytes")).longValue(), reserved = ((Number) workspace.get("reserved_bytes")).longValue();
        if (delta > WORKSPACE_LIMIT - used - reserved) throw CaseProblem.quota();
        if (jdbc.update("""
            UPDATE rr.quota_allocation SET charged_bytes=?, updated_at=?, row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND resource_kind='CASE' AND resource_id=?
              AND state='CHARGED' AND charged_bytes=? AND codec_version=?
            """, updated, Timestamp.from(now), workspaceId, caseId, caseId, previous, CaseAccounting.VERSION) != 1)
            throw CaseProblem.unavailable();
        var resource = CaseAccounting.patchResourceId(principal.accountId(), principal.generation(), key);
        allocation(workspaceId, caseId, UUID.randomUUID(), "PATCH_CASE_EFFECT", resource, receipt, now);
        if (jdbc.update("""
            UPDATE rr.workspace SET used_bytes=used_bytes+?, updated_at=?, row_version=row_version+1
            WHERE workspace_id=? AND account_id=?
            """, delta, Timestamp.from(now), workspaceId, principal.accountId()) != 1) throw CaseProblem.unavailable();
    }

    Usage usage(AppPrincipal principal) {
        try {
            return transaction.execute(status -> {
                limits();
                setWorkspace(principal.workspaceId());
                var rows = jdbc.query("""
                    SELECT w.used_bytes, w.reserved_bytes, statement_timestamp() AS observed_at
                    FROM rr.workspace w
                    JOIN rr.account a ON a.account_id = w.account_id
                    WHERE w.workspace_id = ? AND a.account_id = ? AND a.generation = ? AND a.state = 'ACTIVE'
                    """, (rs, row) -> {
                        long used = rs.getLong("used_bytes");
                        long reserved = rs.getLong("reserved_bytes");
                        // Subtract in stages to keep the calculation within int64 even at its limits.
                        long available = Math.max(0, Math.max(0, WORKSPACE_LIMIT - used) - reserved);
                        return new Usage(Long.toString(WORKSPACE_LIMIT), Long.toString(used),
                            Long.toString(reserved), Long.toString(available), CaseAccounting.VERSION,
                            rs.getTimestamp("observed_at").toInstant());
                    }, principal.workspaceId(), principal.accountId(), principal.generation());
                if (rows.size() != 1) throw CaseProblem.notFound();
                return rows.getFirst();
            });
        } catch (DataAccessException | TransactionException failure) {
            throw CaseProblem.unavailable();
        }
    }

    Command command(AppPrincipal principal,String action,String key) {
        if(!Set.of("CREATE_CASE","UPLOAD_INTAKE","START_RUN",PATCH_CASE).contains(action))throw CaseProblem.notFound();commandKey(key);
        return transaction.execute(status->{limits();setWorkspace(principal.workspaceId());
            requireActiveRead(principal);
            var rows=effect(principal,action,key);if(rows.isEmpty())throw CaseProblem.notFound();var row=rows.getFirst();
            UUID effectId = (UUID) row.get("effect_id");
            String kind=(String)row.get("effect_kind");
            String lineage = switch (kind) {
                case "CASE" -> null;
                case "INTAKE" -> "rr.intake i ON i.workspace_id=c.workspace_id AND i.case_id=c.case_id WHERE i.intake_id=?";
                case "RUN" -> "rr.analysis_run r ON r.workspace_id=c.workspace_id AND r.case_id=c.case_id WHERE r.run_id=?";
                default -> throw CaseProblem.notFound();
            };
            if(lineage==null)readCase(principal,effectId);
            else if(!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM rr.case_record c JOIN "+lineage
                    +" AND c.workspace_id=? AND c.state IN ('ACTIVE','ARCHIVED'))",
                Boolean.class,effectId,principal.workspaceId())))throw CaseProblem.notFound();
            return new Command("COMMITTED",(String)row.get("effect_kind"),effectId.toString());
        });
    }

    private List<Map<String,Object>> effect(AppPrincipal principal,String action,String key) {
        return jdbc.queryForList("SELECT fingerprint_version,fingerprint,effect_id,effect_kind,outcome_code FROM rr.command_effect WHERE account_id=? AND account_generation=? AND action=? AND client_key=?",principal.accountId(),principal.generation(),action,key);
    }
    private void requireActiveLocked(AppPrincipal principal) {
        var rows=jdbc.queryForList("SELECT account_id FROM rr.account WHERE account_id=? AND generation=? AND state='ACTIVE' FOR UPDATE",principal.accountId(),principal.generation());if(rows.size()!=1)throw CaseProblem.notFound();
    }
    private void requireActiveRead(AppPrincipal principal) {
        var rows=jdbc.queryForList("SELECT account_id FROM rr.account WHERE account_id=? AND generation=? AND state='ACTIVE' FOR SHARE",principal.accountId(),principal.generation());if(rows.size()!=1)throw CaseProblem.notFound();
    }
    private void allocation(UUID workspace,UUID caseId,UUID allocation,String kind,UUID resource,long bytes,Instant now){jdbc.update("INSERT INTO rr.quota_allocation(workspace_id,case_id,allocation_id,resource_kind,resource_id,codec_version,state,reserved_bytes,charged_bytes,created_at,updated_at,row_version) VALUES(?,?,?,?,?,'AccountingCodecV1','CHARGED',0,?,?,?,1)",workspace,caseId,allocation,kind,resource,bytes,Timestamp.from(now),Timestamp.from(now));}
    private void setWorkspace(UUID workspace){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}
    private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
    private static void commandKey(String key){if(key==null||!key.matches("[A-Za-z0-9_-]{16,128}"))throw CaseProblem.malformed();}

    private View readCase(AppPrincipal principal,UUID caseId) {
        String sql="SELECT c.case_id,c.title,c.purpose_context::text,c.provider_namespace::text,c.app_namespace::text,c.state,c.generation,c.created_at,c.updated_at,c.row_version FROM rr.case_record c JOIN rr.workspace w ON w.workspace_id=c.workspace_id JOIN rr.account a ON a.account_id=w.account_id WHERE c.workspace_id=? AND c.case_id=? AND c.state IN ('ACTIVE','ARCHIVED') AND a.account_id=? AND a.generation=? AND a.state='ACTIVE'";
        var rows=jdbc.query(sql,(rs,n)->view(rs),principal.workspaceId(),caseId,principal.accountId(),principal.generation());if(rows.size()!=1)throw CaseProblem.notFound();return rows.getFirst();
    }
    private static View view(java.sql.ResultSet rs)throws java.sql.SQLException{String purpose=rs.getString("purpose_context");return new View(rs.getObject("case_id",UUID.class).toString(),rs.getString("title"),purpose==null?Map.of():CaseJson.databaseObject(purpose),new Namespaces(CaseJson.databaseObject(rs.getString("provider_namespace")),CaseJson.databaseObject(rs.getString("app_namespace"))),rs.getString("state"),Long.toString(rs.getLong("generation")),rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("updated_at").toInstant(),rs.getLong("row_version"));}
}
