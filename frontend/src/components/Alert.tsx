import type { ReactNode } from "react";

export type AlertTone = "neutral" | "success" | "danger";

/**
 * A notice. An error is an alert, which screen readers announce as it appears, so it comes and
 * goes with its text. The other tones write into a status region that stays in the page while
 * empty: several screen readers announce only changes inside a live region that already existed.
 * So render a notice that can appear on a shown view always, with "" while there is none.
 */
export function Alert({ tone = "neutral", children }: { tone?: AlertTone; children?: ReactNode }) {
  if (tone === "danger") {
    return children ? (
      <div className="alert alert--danger" role="alert">
        {children}
      </div>
    ) : null;
  }

  return (
    <div className="alert-region" role="status">
      {children ? <div className={`alert alert--${tone}`}>{children}</div> : null}
    </div>
  );
}
