import { ApiFailure } from './case-transport';
import type { SessionTransport } from './session-transport';

export type IntakeState='RECEIVING'|'VALIDATION_PENDING'|'VALIDATING'|'VALIDATED'|'ACCEPTED'|'REJECTED'|'LOST'|'EXPIRED';
export type IntakeView={id:string;state:IntakeState;errors:{path:string;reason:string}[];counts?:{paymentIntents:string|number;charges:string|number;orders:string|number};inputVersionId?:string;validationSystemMs?:string|number;expiresAt:string;truncated?:boolean};
export type IntakeFiles={provider:File;application:File};
const hex=(bytes:ArrayBuffer)=>Array.from(new Uint8Array(bytes),value=>value.toString(16).padStart(2,'0')).join('');

export class IntakeTransport {
  constructor(private session:SessionTransport,private request:typeof fetch=(input,init)=>fetch(input,init)){}
  async submit(caseId:string,files:IntakeFiles,key:string):Promise<IntakeView>{
    const [csrf,providerDigest,applicationDigest]=await Promise.all([this.json<{token:string;headerName:string}>(await this.request('/api/csrf',{credentials:'same-origin',cache:'no-store'})),crypto.subtle.digest('SHA-256',await files.provider.arrayBuffer()).then(hex),crypto.subtle.digest('SHA-256',await files.application.arrayBuffer()).then(hex)]);
    if(csrf.headerName!=='X-CSRF-TOKEN')throw new ApiFailure(503,'dependency_unavailable');const body=new FormData();body.append('provider',files.provider);body.append('application',files.application);
    try{return this.json<IntakeView>(await this.request(`/api/v1/cases/${encodeURIComponent(caseId)}/intakes`,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Command-Key':key,'X-CSRF-TOKEN':csrf.token,'X-RR-Provider-SHA256':providerDigest,'X-RR-Application-SHA256':applicationDigest},body}));}
    catch(error){if(error instanceof ApiFailure)throw error;try{const effect=await this.json<{state:string;effectKind:string;effectId?:string}>(await this.request(`/api/v1/commands/UPLOAD_INTAKE/${encodeURIComponent(key)}`,{credentials:'same-origin',cache:'no-store'}));if(effect.state==='COMMITTED'&&effect.effectKind==='INTAKE'&&effect.effectId)return this.detail(caseId,effect.effectId);}catch(reconcile){if(reconcile instanceof ApiFailure&&reconcile.status!==404)throw reconcile;}throw new ApiFailure(503,'command_pending');}
  }
  async detail(caseId:string,intakeId:string):Promise<IntakeView>{return this.json<IntakeView>(await this.request(`/api/v1/cases/${encodeURIComponent(caseId)}/intakes/${encodeURIComponent(intakeId)}`,{credentials:'same-origin',cache:'no-store'}));}
  private async json<T>(response:Response):Promise<T>{if(response.status===401){this.session.invalidate();throw new ApiFailure(401,'unauthenticated');}if(!response.ok){let code='internal_error';try{const body=await response.json() as {code?:string};if(body.code)code=body.code;}catch{/* bounded fallback */}throw new ApiFailure(response.status,code);}return response.json() as Promise<T>;}
}
