/** Audit log entries in plain words; the code itself is shown on hover. */
const labels: Record<string, string> = {
  "admin.export": "Exported all documents",
  "ai.provider_create": "Added an AI provider",
  "ai.provider_delete": "Removed an AI provider",
  "ai.provider_update": "Changed an AI provider",
  "ai.tuning": "Changed AI settings",
  "ai.tuning_reset": "Reset AI settings",
  "auth.2fa_disabled": "Turned off two-step sign-in",
  "auth.2fa_enabled": "Turned on two-step sign-in",
  "auth.2fa_failed": "Wrong two-step code",
  "auth.2fa_recovery_regenerated": "Made new recovery codes",
  "auth.2fa_reset": "Reset someone's two-step sign-in",
  "auth.login": "Signed in",
  "auth.login_failed": "Sign-in failed",
  "document.delete": "Deleted a document forever",
  "document.unlock": "Removed a PDF's password",
  "folder.create": "Added a watched folder",
  "instance.setup": "Set up this server",
  "invite.accept": "Accepted an invitation",
  "invite.create": "Invited someone",
  "invite.revoke": "Withdrew an invitation",
  "settings.oidc": "Changed single sign-on settings",
  "settings.server": "Changed server settings",
  "settings.smtp": "Changed email settings",
  "share.create": "Shared with a link",
  "share.revoke": "Turned off a shared link",
  "space.member_remove": "Removed someone from a space",
  "space.member_set": "Added someone to a space or changed their role",
  "task.retry_failed": "Retried failed processing",
  "token.create": "Created an API token",
  "token.revoke": "Removed an API token",
  "user.create": "Added a user",
  "user.delete": "Deleted a user",
  "user.identity_link": "Connected single sign-on",
  "user.identity_unlink": "Disconnected single sign-on",
  "user.password_change": "Changed a password",
  "user.update": "Changed a user",
  "worker.create": "Added a worker",
  "worker.delete": "Removed a worker",
  "worker.rotate_token": "Made a new worker token",
};

export const auditLabel = (action: string): string => labels[action] ?? action;

/** The details of an entry, without the values only a program needs. */
export function auditDetails(details: Record<string, unknown>): string {
  return Object.entries(details)
    .filter(([k, v]) => v !== null && v !== "" && k !== "id" && !k.endsWith("_id"))
    .map(([k, v]) => {
      const name = k.replace(/_/g, " ");
      if (v === true) return name;
      if (v === false) return `no ${name}`;
      return `${name}: ${Array.isArray(v) ? v.join(", ") : typeof v === "object" ? JSON.stringify(v) : v}`;
    })
    .join(" · ");
}
