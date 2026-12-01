package dev.reconrail.cases;

final class CaseProblem extends RuntimeException {
    private final int status;
    private final String code;

    CaseProblem(int status, String code) {
        super(code, null, false, false);
        this.status = status;
        this.code = code;
    }

    int status() { return status; }
    String code() { return code; }

    static CaseProblem invalid() { return new CaseProblem(422, "invalid_request"); }
    static CaseProblem malformed() { return new CaseProblem(400, "invalid_request"); }
    static CaseProblem notFound() { return new CaseProblem(404, "not_found"); }
    static CaseProblem conflict() { return new CaseProblem(409, "idempotency_conflict"); }
    static CaseProblem invalidCursor() { return new CaseProblem(400, "invalid_cursor"); }
    static CaseProblem quota() { return new CaseProblem(409, "quota_exceeded"); }
    static CaseProblem unavailable() { return new CaseProblem(503, "dependency_unavailable"); }
    static CaseProblem precondition() { return new CaseProblem(428, "precondition_required"); }
    static CaseProblem stale() { return new CaseProblem(412, "stale_resource"); }
    static CaseProblem busy() { return new CaseProblem(409, "busy"); }
    static CaseProblem inactive() { return new CaseProblem(409, "case_not_active"); }
}
