import { ApiFailure, type CaseOperation } from './case-transport';
import type { SessionInfo, SessionTransport } from './session-transport';

export class ClosureTransport {
  private receipt?: string;

  constructor(private session: SessionTransport, private request: typeof fetch = (input, init) => fetch(input, init)) {}

  takeReceipt(): string | undefined {
    const value = this.receipt;
    this.receipt = undefined;
    return value;
  }

  start(signal: AbortSignal): Promise<void> {
    return this.session.privateRead(signal, async current => {
      const result = await this.command('closure-reauthentication', crypto.randomUUID(), { confirm: true }, current, 'manual');
      if (result.type !== 'opaqueredirect' && result.status !== 303) throw await this.failure(result);
    });
  }

  async close(account: SessionInfo, key: string, signal: AbortSignal): Promise<boolean> {
    const result = await this.session.privateRead(signal, async current => {
      const response = await this.command('closures', key, {
        confirm: true, expectedGeneration: account.sessionGeneration, closureConfirmation: account.closureConfirmation,
      }, current);
      if (response.status === 200 || response.status === 202) {
        const body = await response.json() as { statusReceipt?: string };
        return { confirmed: true, receipt: body.statusReceipt };
      }
      const failure = await this.failure(response);
      if (failure.code === 'command_pending' || response.status === 401) return { confirmed: false };
      throw failure;
    });
    this.receipt = result.receipt;
    this.session.invalidate();
    return result.confirmed;
  }

  async checkCommand(key: string, signal: AbortSignal): Promise<'accepted' | 'inaccessible' | 'absent'> {
    const status = await this.session.privateRead(signal, async current => {
      const response = await this.request('/api/v1/commands/CLOSE_ACCOUNT/' + encodeURIComponent(key), {
        credentials: 'same-origin', cache: 'no-store', redirect: 'error', signal: current,
      });
      if (response.status === 404 || response.status === 401 || response.ok) return response.status;
      throw await this.failure(response);
    });
    if (status === 404) return 'absent';
    this.session.invalidate();
    return status === 401 ? 'inaccessible' : 'accepted';
  }

  async status(receipt: string, signal: AbortSignal): Promise<CaseOperation> {
    const response = await this.request('/api/v1/closure-status', {
      method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error', signal,
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ receipt }),
    });
    if (!response.ok) throw await this.failure(response);
    return await response.json() as CaseOperation;
  }

  private async command(path: string, key: string, body: object, signal: AbortSignal, redirect: RequestRedirect = 'error') {
    const token = await this.request('/api/csrf', { credentials: 'same-origin', cache: 'no-store', signal });
    if (!token.ok) throw await this.failure(token);
    const csrf = await token.json() as { token: string; headerName: string };
    if (csrf.headerName !== 'X-CSRF-TOKEN' || !csrf.token) throw new Error('SESSION_UNAVAILABLE');
    return this.request('/api/v1/account/' + path, {
      method: 'POST', credentials: 'same-origin', cache: 'no-store', redirect, signal,
      headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrf.token, 'Command-Key': key },
      body: JSON.stringify(body),
    });
  }

  private async failure(response: Response) {
    const body = await response.json().catch(() => ({})) as { code?: string };
    return new ApiFailure(response.status, body.code ?? 'request_failed');
  }
}
