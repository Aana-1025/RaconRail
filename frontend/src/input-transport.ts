import { ApiFailure } from './case-transport';
import type { SessionTransport } from './session-transport';

export type InputView={id:string;ordinal:string;digests:{provider:string;application:string};versions:{normalizerVersion:string};namespaces:{provider:{provider:'stripe';accountId:string;sandboxId:string;livemode:false};application:{systemId:string;environmentId:string}};captureContext:{captureId:string;providerCapturedAt:string;applicationCapturedAt:string;providerCoverage:string;applicationCoverage:string;providerSourceVersion:string;applicationSourceVersion:string;providerExporterVersion:string;applicationExporterVersion:string};counts:{paymentIntents:string;charges:string;orders:string};validationSystemMs:string};
export type InputPage={items:InputView[];nextCursor?:string};
export type RecordFact={kind:'payment_intent'|'charge'|'order';id:string;observation:{readStart?:string;readEnd?:string;clockErrorUs?:string};[field:string]:unknown};
export type RecordView={record:RecordFact;source:{artifactRole:'provider'|'application';recordIndex:number;fieldPointer:string}};
export type RecordPage={items:RecordView[];nextCursor?:string};

export class InputTransport{
  constructor(private session:SessionTransport,private request:typeof fetch=(input,init)=>fetch(input,init)){}
  list(caseId:string,pageSize=20,cursor?:string,signal?:AbortSignal) {
    const query = new URLSearchParams({pageSize:String(pageSize)});
    if (cursor) query.set('cursor',cursor);
    return this.read<InputPage>(`/api/v1/cases/${encodeURIComponent(caseId)}/inputs?${query}`,signal);
  }
  detail(caseId:string,inputId:string,signal?:AbortSignal) {
    return this.read<InputView>(`/api/v1/cases/${encodeURIComponent(caseId)}/inputs/${encodeURIComponent(inputId)}`,signal);
  }
  private read<T>(path:string, signal?:AbortSignal) {
    return this.session.privateRead(signal, async current => {
      const response = await this.request(path,{credentials:'same-origin',cache:'no-store',signal:current});
      current.throwIfAborted();
      return this.json<T>(Promise.resolve(response));
    });
  }
  records(caseId:string,inputId:string,pageSize=20,cursor?:string){const query=new URLSearchParams({pageSize:String(pageSize)});if(cursor)query.set('cursor',cursor);return this.json<RecordPage>(this.request(`/api/v1/cases/${encodeURIComponent(caseId)}/inputs/${encodeURIComponent(inputId)}/records?${query}`,{credentials:'same-origin',cache:'no-store'}));}
  private async json<T>(request:Promise<Response>){const response=await request;if(response.status===401){this.session.invalidate();throw new ApiFailure(401,'unauthenticated');}if(!response.ok){let code='internal_error';try{const body=await response.json() as {code?:string};if(body.code)code=body.code;}catch{/* bounded fallback */}throw new ApiFailure(response.status,code);}return response.json() as Promise<T>;}
}
