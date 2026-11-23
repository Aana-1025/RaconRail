package dev.reconrail.investigations.run;

final class RunProblem extends RuntimeException {
    private final int status; private final String code;
    RunProblem(int status,String code){super(code,null,false,false);this.status=status;this.code=code;}
    int status(){return status;} String code(){return code;}
    static RunProblem malformed(){return new RunProblem(400,"invalid_request");}
    static RunProblem invalid(){return new RunProblem(422,"invalid_request");}
    static RunProblem notFound(){return new RunProblem(404,"not_found");}
    static RunProblem conflict(){return new RunProblem(409,"idempotency_conflict");}
    static RunProblem active(){return new RunProblem(409,"run_already_active");}
    static RunProblem capacity(){return new RunProblem(429,"analysis_capacity_reached");}
    static RunProblem quota(){return new RunProblem(409,"quota_exceeded");}
    static RunProblem unavailable(){return new RunProblem(503,"dependency_unavailable");}
    static RunProblem invalidCursor(){return new RunProblem(400,"invalid_cursor");}
}
