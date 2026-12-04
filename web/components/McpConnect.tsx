"use client";

import { useEffect, useState } from "react";
import { api, type McpToken, type McpTokens } from "@/lib/api";
import { Problems } from "./Problems";

const day = (iso: string) => new Date(iso).toLocaleDateString(undefined, { day: "numeric", month: "short", year: "numeric" });

/**
 * Profile card: connect an AI assistant (Claude Code, Cursor, VS Code...) to the MCP server with a personal token.
 * The token is shown once, right after it's made; afterwards only its name and dates are listed.
 */
export function McpConnect() {
  const [state, setState] = useState<McpTokens | null>(null);
  const [label, setLabel] = useState("");
  const [created, setCreated] = useState<{ token: string; endpoint: string } | null>(null);
  const [copied, setCopied] = useState<string | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);

  const refresh = () => api.mcpTokens().then(setState).catch(setError);
  useEffect(() => {
    refresh();
  }, []);

  async function create() {
    setBusy(true);
    setError(null);
    try {
      const made = await api.createMcpToken(label.trim() || "AI assistant");
      setCreated({ token: made.token, endpoint: made.endpoint });
      setLabel("");
      refresh();
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  async function remove(t: McpToken) {
    if (!window.confirm(`Disconnect "${t.label}"? The assistant using it will lose access straight away.`)) return;
    await api.revokeMcpToken(t.id).catch(setError);
    refresh();
  }

  async function copy(what: string, text: string) {
    await navigator.clipboard.writeText(text).catch(() => undefined);
    setCopied(what);
    setTimeout(() => setCopied(null), 1500);
  }

  const tokens = state?.tokens ?? [];
  const endpoint = created?.endpoint ?? state?.endpoint ?? "";
  const claudeCode = created && `claude mcp add --transport http trulyapply ${endpoint} --header "Authorization: Bearer ${created.token}"`;
  const jsonConfig =
    created &&
    JSON.stringify({ mcpServers: { trulyapply: { url: endpoint, headers: { Authorization: `Bearer ${created.token}` } } } }, null, 2);

  return (
    <section className="card stack" style={{ gap: 10 }}>
      <h2>AI assistants</h2>
      <p className="muted small" style={{ margin: 0 }}>
        Let an AI assistant use your matches, tailor applications, update your tracker and prepare interviews, through MCP.
        It acts only on your account and never submits an application.
      </p>

      {tokens.length > 0 && (
        <ul className="stack small" style={{ gap: 6, margin: 0, paddingLeft: 0, listStyle: "none" }}>
          {tokens.map((t) => (
            <li key={t.id} className="row" style={{ justifyContent: "space-between", gap: 8 }}>
              <span>
                <strong>{t.label}</strong>
                <span className="hint"> · added {day(t.createdAt)} · {t.lastUsedAt ? `last used ${day(t.lastUsedAt)}` : "not used yet"}</span>
              </span>
              <button type="button" className="btn btn-ghost small" onClick={() => remove(t)}>
                Disconnect
              </button>
            </li>
          ))}
        </ul>
      )}

      {created ? (
        <div className="stack" style={{ gap: 8 }}>
          <div className="notice notice-warn small">Copy your token now. It won&apos;t be shown again.</div>
          <label className="field">
            Server URL
            <input className="input" readOnly value={endpoint} onFocus={(e) => e.currentTarget.select()} />
          </label>
          <label className="field">
            Token (send as <code>Authorization: Bearer …</code>)
            <input className="input" readOnly value={created.token} onFocus={(e) => e.currentTarget.select()} />
          </label>
          <div className="row" style={{ gap: 8 }}>
            <button type="button" className="btn btn-secondary small" onClick={() => copy("claude", claudeCode!)}>
              {copied === "claude" ? "Copied" : "Copy Claude Code command"}
            </button>
            <button type="button" className="btn btn-secondary small" onClick={() => copy("json", jsonConfig!)}>
              {copied === "json" ? "Copied" : "Copy Cursor / VS Code config"}
            </button>
          </div>
          <span className="hint">
            Works with assistants that let you add a header, such as Claude Code, Cursor, VS Code and the MCP Inspector.
          </span>
          <button type="button" className="btn btn-ghost small" style={{ alignSelf: "flex-start", paddingInline: 0 }} onClick={() => setCreated(null)}>
            Done
          </button>
        </div>
      ) : tokens.length < (state?.max ?? 5) ? (
        <div className="row" style={{ gap: 8 }}>
          <input
            className="input"
            style={{ flex: 1, minWidth: 140 }}
            placeholder="Name, e.g. Claude Code"
            maxLength={60}
            value={label}
            onChange={(e) => setLabel(e.target.value)}
          />
          <button type="button" className="btn btn-secondary" onClick={create} disabled={busy || !state}>
            {busy ? "Connecting…" : "Connect an assistant"}
          </button>
        </div>
      ) : (
        <span className="hint">You have {state?.max} connections. Disconnect one to add another.</span>
      )}
      <Problems error={error} />
    </section>
  );
}
