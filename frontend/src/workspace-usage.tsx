import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router';
import type { ReactNode } from 'react';
import { useSession } from './cases';
import type { CaseTransport, WorkspaceUsage } from './case-transport';
import styles from './cases.module.css';

const counters = [
  ['quotaBytes', 'Quota'],
  ['usedBytes', 'Used'],
  ['reservedBytes', 'Reserved for pending work'],
  ['availableBytes', 'Available at observation'],
] as const satisfies readonly (readonly [keyof WorkspaceUsage, string])[];

export function WorkspaceUsagePage({ api, children }: { api: CaseTransport; children?: ReactNode }) {
  const { accountId, workspaceId, sessionGeneration } = useSession();
  const usage = useQuery({
    queryKey: ['workspace-usage', accountId, workspaceId, sessionGeneration],
    queryFn: ({ signal }) => api.usage(signal),
  });
  return <div className={styles.page}>
    <nav className={styles.breadcrumb} aria-label="Breadcrumb"><Link to="/cases">Cases</Link></nav>
    <header className={styles.caseHeader}><div>
      <p className={styles.eyebrow}>Private account</p>
      <h1 tabIndex={-1}>Workspace usage</h1>
      <p>Logical bytes include saved evidence, case history, and retained metadata.</p>
    </div></header>
    <section className={`${styles.paper} ${styles.usagePaper}`} aria-labelledby="usage-snapshot" aria-busy={usage.isFetching}>
      <header><div>
        <h2 id="usage-snapshot">Storage snapshot</h2>
        <p>Availability can change before new work is admitted.</p>
      </div><button type="button" className={styles.secondary} aria-disabled={usage.isFetching}
        onClick={() => {
          if (!usage.isFetching) void usage.refetch({ cancelRefetch: false });
        }}>Refresh usage</button></header>
      {usage.isFetching && <p role="status">Reading current workspace usage…</p>}
      {!usage.isFetching && usage.isError && <p className={styles.error} role="alert">Workspace usage is unavailable. Refresh to try again.</p>}
      {!usage.isFetching && !usage.isError && usage.data && <Snapshot usage={usage.data}/>}
    </section>
    {children}
  </div>;
}

function Snapshot({ usage }: { usage: WorkspaceUsage }) {
  return <>
    <dl className={styles.usageCounters}>{counters.map(([key, label]) => <div key={key}>
      <dt>{label}</dt><dd>{BigInt(usage[key]).toLocaleString()} bytes</dd>
    </div>)}</dl>
    <p>Observed <time dateTime={usage.observedAt}>{usage.observedAt}</time> · {usage.accountingVersion}</p>
  </>;
}
