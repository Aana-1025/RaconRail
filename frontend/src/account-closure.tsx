import { useEffect, useRef, useState, type FormEvent } from 'react';
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router';
import { ApiFailure, type CaseOperation } from './case-transport';
import { useSession } from './cases';
import type { ClosureTransport } from './closure-transport';
import styles from './cases.module.css';

export function AccountClosurePanel({ api }: { api: ClosureTransport }) {
  const session = useSession();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [needsSignIn, setNeedsSignIn] = useState(false);
  const [checking, setChecking] = useState(false);
  const [notice, setNotice] = useState('');
  const active = useRef<AbortController>(undefined);
  const commandKey = useRef<string>(undefined);
  useEffect(() => () => active.current?.abort(), []);
  const ready = Boolean(session.closureConfirmation) && !needsSignIn;
  if (!session.capabilities.includes('CLOSE_ACCOUNT')) return null;

  async function submit(event: FormEvent) {
    event.preventDefault();
    if ((!confirmed && !checking) || active.current) return;
    const request = new AbortController();
    active.current = request;
    setBusy(true);
    setConfirmed(false);
    setNotice('');
    try {
      if (checking && commandKey.current) {
        const status = await api.checkCommand(commandKey.current, request.signal);
        if (status === 'absent') {
          setChecking(false);
          setNotice('This request has no recorded outcome. You can confirm again to retry the same request.');
        } else {
          void navigate('/closure-status', { replace: true, state: { accepted: status === 'accepted' } });
        }
      } else if (!ready) {
        await api.start(request.signal);
        window.location.assign('/auth/closure-continue');
      } else {
        commandKey.current ??= crypto.randomUUID();
        const accepted = await api.close(session, commandKey.current, request.signal);
        void navigate('/closure-status', { replace: true, state: { accepted } });
      }
    } catch (failure) {
      if (request.signal.aborted) return;
      if (failure instanceof ApiFailure && failure.code === 'reauthentication_required') {
        commandKey.current = undefined;
        setNeedsSignIn(true);
        setNotice('Your confirmation expired. Sign in again before submitting closure.');
      } else {
        if (ready) setChecking(true);
        setNotice(ready ? 'Closure could not be confirmed. Check the original request.' : 'Could not start a fresh sign-in. Try again.');
      }
    } finally {
      active.current = undefined;
      if (!request.signal.aborted) setBusy(false);
    }
  }

  return <section className={`${styles.paper} ${styles.usagePaper}`} aria-labelledby="close-account">
    <h2 id="close-account">Close account</h2>
    <p>Closing your ReconRail account is permanent. It revokes workspace access and starts removing your cases and saved evidence.</p>
    {params.get('closure') === 'expired' && !ready && <p role="status">Start a fresh sign-in to confirm closure.</p>}
    <form onSubmit={submit}>
      <p>{ready ? 'Save the receipt shown after closure to check cleanup progress.' : 'Sign in again with the same account before you can submit closure.'}</p>
      {!checking && <label><input type="checkbox" checked={confirmed} onChange={event => setConfirmed(event.target.checked)} disabled={busy}/>{' '}
        {ready ? 'I confirm permanent closure of my account.' : 'I want to continue to closure confirmation.'}
      </label>}
      <p><button type="submit" className={styles.secondary} disabled={(!confirmed && !checking) || busy}>
        {checking ? 'Check closure request' : ready ? 'Permanently close account' : 'Continue to fresh sign-in'}
      </button></p>
    </form>
    {notice && <p className={styles.error} role="alert">{notice}</p>}
  </section>;
}

const phases: Record<CaseOperation['phase'], string> = {
  PREPARING: 'Preparing closure', JOURNALED: 'Recording closure', FENCED: 'Access revoked',
  CLEANING: 'Removing saved data', ACTIVE_DATA_REMOVED: 'Active data removed',
  RETIREMENT_PENDING: 'Finishing account retirement', RETIRED: 'Account retired',
};

export function ClosureStatusPage({ api }: { api: ClosureTransport }) {
  const { state: routeState } = useLocation();
  const [receipt, setReceipt] = useState('');
  const [issued, setIssued] = useState(false);
  const [operation, setOperation] = useState<CaseOperation>();
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const active = useRef<AbortController>(undefined);
  useEffect(() => {
    const value = api.takeReceipt();
    if (value) { setReceipt(value); setIssued(true); }
    return () => active.current?.abort();
  }, [api]);

  async function check(event: FormEvent) {
    event.preventDefault();
    const value = receipt.trim();
    if (active.current || !value) return;
    const request = new AbortController();
    active.current = request;
    setBusy(true);
    setOperation(undefined);
    setNotice('');
    try { setOperation(await api.status(value, request.signal)); }
    catch (failure) {
      if (request.signal.aborted) return;
      setNotice(failure instanceof ApiFailure && failure.status === 404 ? 'This receipt is invalid or has expired.'
        : failure instanceof ApiFailure && failure.status === 429 ? 'Too many checks. Wait a moment and try again.' : 'Status is temporarily unavailable.');
    } finally {
      active.current = undefined;
      if (!request.signal.aborted) setBusy(false);
    }
  }

  return <div className={styles.page}>
    <nav className={styles.breadcrumb} aria-label="Breadcrumb"><Link to="/">Home</Link></nav>
    <header className={styles.caseHeader}><div><h1 tabIndex={-1}>Account closure status</h1></div></header>
    <section className={`${styles.paper} ${styles.usagePaper}`}>
      {issued ? <p role="status">Closure accepted. Copy and save this private receipt before leaving. ReconRail displays it only once.</p>
        : <p>{routeState?.accepted === false ? 'The closure outcome could not be confirmed. If you saved a receipt, use it here.'
          : routeState?.accepted === true ? 'Closure was accepted. Use your saved receipt to check progress.' : 'Use your private receipt to check progress.'}</p>}
      <form onSubmit={check}>
        <label htmlFor="closure-receipt">Closure receipt</label>{' '}
        <input id="closure-receipt" type="text" value={receipt} maxLength={43} autoComplete="off" spellCheck={false} required
          onChange={event => { setReceipt(event.target.value); setIssued(false); setOperation(undefined); setNotice(''); }} readOnly={busy}/>{' '}
        <button type="submit" className={styles.secondary} disabled={!receipt.trim()}
          aria-disabled={busy || !receipt.trim()}>{busy ? 'Checking…' : 'Check status'}</button>
      </form>
      {notice && <p role="alert" className={styles.error}>{notice}</p>}
      {operation && <div role="status"><p><strong>{phases[operation.phase]}</strong></p>
        {operation.activeRemovedAt && <p>Active data removed <time dateTime={operation.activeRemovedAt}>{operation.activeRemovedAt}</time></p>}
        {operation.retiredAt && <p>Retired <time dateTime={operation.retiredAt}>{operation.retiredAt}</time></p>}
        {operation.retentionBreach && <p>Backup retirement exceeded its retention deadline.</p>}
      </div>}
    </section>
  </div>;
}
