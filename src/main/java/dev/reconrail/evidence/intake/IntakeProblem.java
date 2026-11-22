package dev.reconrail.evidence.intake;

final class IntakeProblem extends RuntimeException {
    private final int status; private final String code;
    IntakeProblem(int status,String code){super(code,null,false,false);this.status=status;this.code=code;}
    IntakeProblem(int status,String code,Throwable cause){super(code,cause,false,false);this.status=status;this.code=code;}
    int status(){return status;} String code(){return code;}
    static IntakeProblem invalid(){return new IntakeProblem(400,"invalid_intake");}
    static IntakeProblem tooLarge(){return new IntakeProblem(413,"intake_too_large");}
    static IntakeProblem busy(){return new IntakeProblem(429,"intake_capacity_reached");}
    static IntakeProblem unavailable(){return new IntakeProblem(503,"dependency_unavailable");}
    static IntakeProblem unavailable(Throwable cause){return new IntakeProblem(503,"dependency_unavailable",cause);}
    static IntakeProblem notFound(){return new IntakeProblem(404,"not_found");}
    static IntakeProblem conflict(){return new IntakeProblem(409,"idempotency_conflict");}
    static IntakeProblem invalidCursor(){return new IntakeProblem(400,"invalid_cursor");}
}
