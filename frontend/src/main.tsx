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
const router = createBrowserRouter([{ element: <Shell/>, children: [
  { path: '/', element: <Landing/> }, { path: '/guide', element: <Guide/> },
  { path: '/example', element: <Example/> },
  { path: '/sign-in', element: <SignIn transport={sessionTransport}/> },
  { path: '/cases', element: <PrivateRoute transport={sessionTransport}><CasesHome api={caseTransport}/></PrivateRoute> },
  { path: '/cases/new', element: <PrivateRoute transport={sessionTransport}><CreateCasePage api={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId', element: <PrivateRoute transport={sessionTransport}><CaseDetailPage api={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/settings', element: <PrivateRoute transport={sessionTransport}><CaseSettingsPage api={caseTransport}/></PrivateRoute> },
  { path: '/operations/:operationId', element: <PrivateRoute transport={sessionTransport}><CaseOperationPage api={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/history', element: <PrivateRoute transport={sessionTransport}><HistoryPage inputs={inputTransport} runs={runTransport} cases={caseTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/compare', element: <PrivateRoute transport={sessionTransport}><ComparePage inputs={inputTransport} runs={runTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/intakes', element: <PrivateRoute transport={sessionTransport}><IntakePage api={intakeTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/intakes/:intakeId', element: <PrivateRoute transport={sessionTransport}><IntakePage api={intakeTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/inputs', element: <PrivateRoute transport={sessionTransport}><InputHistoryPage api={inputTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/inputs/:inputId', element: <PrivateRoute transport={sessionTransport}><InputReviewPage api={inputTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/inputs/:inputId/review', element: <PrivateRoute transport={sessionTransport}><RunReviewPage inputs={inputTransport} runs={runTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/runs/:runId', element: <PrivateRoute transport={sessionTransport}><RunStatusPage runs={runTransport}/></PrivateRoute> },
  { path: '/cases/:caseId/runs/:runId/findings/:findingId?', element: <PrivateRoute transport={sessionTransport}><FindingsPage runs={runTransport} cases={caseTransport}/></PrivateRoute> },
  { path: '/account', element: <PrivateRoute transport={sessionTransport}><WorkspaceUsagePage api={caseTransport}><AccountClosurePanel api={closureTransport}/></WorkspaceUsagePage></PrivateRoute> },
  { path: '/closure-status', element: <ClosureStatusPage api={closureTransport}/> },
  { path: '*', element: <MissingPage/> },
]}]);
ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode><QueryClientProvider client={queryClient}><RouterProvider router={router}/></QueryClientProvider></React.StrictMode>,
);
