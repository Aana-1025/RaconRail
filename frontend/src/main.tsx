import React from 'react';
import ReactDOM from 'react-dom/client';
import { createBrowserRouter, RouterProvider } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { Shell, Landing, Guide, Example, MissingPage } from './shell';
import './global.css';
import { SessionTransport } from './session-transport';
import { SignIn } from './sign-in';
import { CaseTransport } from './case-transport';
import { PrivateRoute, CasesHome, CreateCasePage, CaseDetailPage } from './cases';
import { IntakeTransport } from './intake-transport';
import { IntakePage } from './intake';
import { InputTransport } from './input-transport';
import { InputHistoryPage, InputReviewPage } from './input';
import { RunTransport } from './run-transport';
import { RunReviewPage, RunStatusPage } from './runs';
import { FindingsPage } from './findings';
import { HistoryPage, ComparePage } from './history';
import { WorkspaceUsagePage } from './workspace-usage';
import { CaseOperationPage, CaseSettingsPage } from './case-settings';
import { AccountClosurePanel, ClosureStatusPage } from './account-closure';
import { ClosureTransport } from './closure-transport';

const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
const sessionTransport = new SessionTransport(()=>{queryClient.clear();});
const caseTransport = new CaseTransport(sessionTransport);
const intakeTransport = new IntakeTransport(sessionTransport);
const inputTransport = new InputTransport(sessionTransport);
const runTransport = new RunTransport(sessionTransport);
const closureTransport = new ClosureTransport(sessionTransport);
sessionTransport.watch();
const findingsPage = <PrivateRoute transport={sessionTransport}><FindingsPage runs={runTransport} cases={caseTransport}/></PrivateRoute>;
const router = createBrowserRouter([{ element: <Shell/>, children: [
  { path: '/', handle: 'Overview', element: <Landing/> },
  { path: '/guide', handle: 'How it works', element: <Guide/> },
  { path: '/example', handle: 'Sandbox example', element: <Example/> },
  { path: '/sign-in', handle: 'Sign in', element: <SignIn transport={sessionTransport}/> },
  { path: '/cases', handle: 'Cases', element: <PrivateRoute transport={sessionTransport}><CasesHome api={caseTransport}/></PrivateRoute> },
  { path: '/cases/new', handle: 'Create case', element: <PrivateRoute transport={sessionTransport}><CreateCasePage api={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId', handle: 'Case overview', element: <PrivateRoute transport={sessionTransport}><CaseDetailPage api={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/settings', handle: 'Case settings', element: <PrivateRoute transport={sessionTransport}><CaseSettingsPage api={caseTransport}/></PrivateRoute> },
  { path: '/operations/:operationId', handle: 'Case deletion status', element: <PrivateRoute transport={sessionTransport}><CaseOperationPage api={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/history', handle: 'Input and run history', element: <PrivateRoute transport={sessionTransport}><HistoryPage inputs={inputTransport} runs={runTransport} cases={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/compare', handle: 'Compare runs', element: <PrivateRoute transport={sessionTransport}><ComparePage inputs={inputTransport} runs={runTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/intakes', handle: 'Add paired evidence', element: <PrivateRoute transport={sessionTransport}><IntakePage api={intakeTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/intakes/:intakeId', handle: 'Intake status', element: <PrivateRoute transport={sessionTransport}><IntakePage api={intakeTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/inputs', handle: 'Accepted inputs', element: <PrivateRoute transport={sessionTransport}><InputHistoryPage api={inputTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/inputs/:inputId', handle: 'Accepted evidence', element: <PrivateRoute transport={sessionTransport}><InputReviewPage api={inputTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/inputs/:inputId/review', handle: 'Review analysis', element: <PrivateRoute transport={sessionTransport}><RunReviewPage inputs={inputTransport} runs={runTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/runs/:runId', handle: 'Run status', element: <PrivateRoute transport={sessionTransport}><RunStatusPage runs={runTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/runs/:runId/findings', handle: 'Findings', element: findingsPage },
  { path: '/cases/:caseId/runs/:runId/findings/:findingId', handle: 'Finding detail', element: findingsPage },
  { path: '/account', handle: 'Workspace usage', element: <PrivateRoute transport={sessionTransport}><WorkspaceUsagePage api={caseTransport}><AccountClosurePanel api={closureTransport}/></WorkspaceUsagePage></PrivateRoute> },
  { path: '/closure-status', handle: 'Account closure status', element: <ClosureStatusPage api={closureTransport}/> },
  { path: '/unavailable', handle: 'Page unavailable', element: <MissingPage/> },
  { path: '*', handle: 'Page unavailable', element: <MissingPage/> },
]}]);
ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode><QueryClientProvider client={queryClient}><RouterProvider router={router}/></QueryClientProvider></React.StrictMode>,
);
