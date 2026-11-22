import { render,screen } from '@testing-library/react';
import { QueryClient,QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter,Route,Routes } from 'react-router';
import { describe,expect,it,vi } from 'vitest';
import { SessionTransport } from './session-transport';
import { IntakeTransport } from './intake-transport';
import { IntakePage } from './intake';

const caseId='00000000-0000-4000-8000-000000000901',intakeId='00000000-0000-4000-8000-000000000902';
const session={accountId:'00000000-0000-4000-8000-000000000801',workspaceId:'00000000-0000-4000-8000-000000000802',sessionGeneration:'1',expiresAt:'2026-11-21T06:00:00Z',capabilities:[]};
function setup(path:string,request:ReturnType<typeof vi.fn>){const client=new QueryClient({defaultOptions:{queries:{retry:false}}});const fetcher=request as unknown as typeof fetch;const auth=new SessionTransport(()=>client.clear(),fetcher);const api=new IntakeTransport(auth,fetcher);return render(<QueryClientProvider client={client}><MemoryRouter initialEntries={[path]}><Routes><Route path="/cases/:caseId/intakes" element={<IntakePage api={api}/>}/><Route path="/cases/:caseId/intakes/:intakeId" element={<IntakePage api={api}/>} /></Routes></MemoryRouter></QueryClientProvider>);}
describe('paired evidence intake',()=>{
  it('uses two native role-labelled JSON inputs and withholds success',()=>{setup(`/cases/${caseId}/intakes`,vi.fn());expect(screen.getByLabelText('Provider evidence').getAttribute('type')).toBe('file');expect(screen.getByLabelText('Application evidence').getAttribute('accept')).toContain('application/json');expect((screen.getByRole('button',{name:'Validate this pair'}) as HTMLButtonElement).disabled).toBe(true);expect(screen.queryByText(/safely accepted/)).toBeNull();});
  it('shows authoritative ACCEPTED counts only after the status API says accepted',async()=>{const view={id:intakeId,state:'ACCEPTED',errors:[],counts:{paymentIntents:1,charges:2,orders:1},inputVersionId:'00000000-0000-4000-8000-000000000903',validationSystemMs:4,expiresAt:'2026-11-22T05:00:00Z'};const request=vi.fn().mockResolvedValueOnce(Response.json(view));setup(`/cases/${caseId}/intakes/${intakeId}`,request);expect(await screen.findByRole('heading',{name:'A new input is safely accepted.'})).toBeTruthy();expect(screen.getByText('Payment intents')).toBeTruthy();expect(screen.getByText('2')).toBeTruthy();});
  it('does not call provisional VALIDATED success',async()=>{const view={id:intakeId,state:'VALIDATED',errors:[],expiresAt:'2026-11-22T05:00:00Z'};const request=vi.fn().mockResolvedValue(Response.json(view));setup(`/cases/${caseId}/intakes/${intakeId}`,request);expect(await screen.findByRole('heading',{name:'The complete pair is being checked.'})).toBeTruthy();expect(screen.queryByText(/safely accepted/)).toBeNull();});
});
