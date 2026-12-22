import { type FormEvent, Fragment, useId, useState } from "react";
import { AFTER_SALES_OPEN_STATUSES, type AfterSalesCase, type AfterSalesStatus } from "../api/dto";
import {
  type AfterSalesCommand,
  refundFailed,
  useAfterSalesCaseDetail,
} from "../hooks/useAfterSales";
import { useNow } from "../hooks/useNow";
import { formatDateTime, formatMoney, timeLeft, utcTimestamp } from "../lib/format";
import {
  ACTOR_LABELS,
  AFTER_SALES_ACTION_LABELS,
  AFTER_SALES_CLOSE_REASON_LABELS,
  AFTER_SALES_REASON_LABELS,
  AFTER_SALES_RESOLUTION_LABELS,
  AFTER_SALES_STATUS_LABELS,
  REFUND_STATUS_LABELS,
} from "../lib/labels";
import { Alert } from "./Alert";
import { ConfirmDialog } from "./ConfirmDialog";
import { Countdown } from "./Countdown";

/** What the deadline of each open status decides when nobody answers (ADR 0002 section 5.5). */
const DEADLINE_LABELS: Readonly<Partial<Record<AfterSalesStatus, string>>> = {
  PENDING_MERCHANT: "Restaurant answers",
  COUNTER_OFFERED: "Offer accepted automatically",
  REJECTED: "Closes",
  IN_ARBITRATION: "Platform decides",
};

/**
 * The statuses a first request can be withdrawn from and still leave the order one more
 * (ADR 0002 section 27): withdrawing after a rejection (the restaurant's, or a declined
 * offer) or while the platform decides ends the order's requests.
 */
const WITHDRAWAL_LEAVES_ANOTHER_REQUEST: ReadonlySet<AfterSalesStatus> = new Set<AfterSalesStatus>([
  "PENDING_MERCHANT",
  "COUNTER_OFFERED",
]);

/** What withdrawing the case means for the order's requests, in the confirmation. */
const withdrawalCopy = (afterSalesCase: AfterSalesCase): string =>
  afterSalesCase.attempt_no > 1
    ? "This is the order's second request: it cannot get another one."
    : WITHDRAWAL_LEAVES_ANOTHER_REQUEST.has(afterSalesCase.status)
      ? "You can request a refund for this order once more while its request window is open."
      : "After a rejection, withdrawing ends this order's refund requests: it cannot get another one.";

/**
 * What a customer reads about a refund that failed. Why it failed (the refund's
 * last_error) is for the platform only; support contacts the customer.
 */
const REFUND_FAILED_LABEL = "Refund failed";
const REFUND_FAILED_COPY =
  "The refund did not go through. Our support team will contact you about it.";

/** The case's status for its customer: a failed refund rather than a REFUNDING that never ends. */
const caseStatusLabel = (afterSalesCase: AfterSalesCase): string =>
  refundFailed(afterSalesCase)
    ? REFUND_FAILED_LABEL
    : AFTER_SALES_STATUS_LABELS[afterSalesCase.status];

/**
 * "Automatic refund $12.78: Refunding" for the refund of a paid order that was cancelled,
 * and support's follow-up once that refund failed.
 */
export function AutomaticRefund({ afterSalesCase }: { afterSalesCase: AfterSalesCase }) {
  const amount = afterSalesCase.approved_amount ?? afterSalesCase.requested_amount;
  return (
    <>
      <p className="after-sales after-sales--automatic">
        Automatic refund {formatMoney(amount, afterSalesCase.currency)}:{" "}
        {caseStatusLabel(afterSalesCase)}
      </p>
      <Alert tone="neutral">{refundFailed(afterSalesCase) ? REFUND_FAILED_COPY : ""}</Alert>
    </>
  );
}

function AfterSalesHistory({
  id,
  afterSalesCase,
  label,
}: {
  id: string;
  afterSalesCase: AfterSalesCase;
  label: string;
}) {
  const detail = useAfterSalesCaseDetail(
    afterSalesCase.id,
    `${afterSalesCase.status}:${afterSalesCase.updated_at}`,
  );

  return (
    <section className="order-history" id={id} aria-label={`Refund history of ${label}`}>
      <div className="order-history__heading">
        <h4>Refund history</h4>
        <button
          className="ghost-button"
          type="button"
          disabled={detail.loading}
          onClick={detail.reload}
        >
          {detail.loading ? "Loading..." : "Refresh history"}
        </button>
      </div>
      <Alert tone="danger">{detail.error}</Alert>
      {detail.history.length ? (
        <ol className="history-list">
          {detail.history.map((entry, index) => (
            <li key={`${entry.occurred_at}:${entry.action}:${index}`}>
              <strong>{AFTER_SALES_ACTION_LABELS[entry.action]}</strong>
              <span>
                by {ACTOR_LABELS[entry.actor_type]}
                {entry.amount !== null ? ` · ${formatMoney(entry.amount, entry.currency)}` : ""}
              </span>
              {entry.note ? <span>Note: {entry.note}</span> : null}
              <time dateTime={utcTimestamp(entry.occurred_at)}>
                {formatDateTime(entry.occurred_at)}
              </time>
            </li>
          ))}
        </ol>
      ) : null}
    </section>
  );
}

/**
 * A customer's refund request: its status, amounts, deadline, the restaurant's and the
 * platform's notes, its refund, and the buttons its status allows. Answering an offer
 * and escalating are refused by the backend after the deadline, so they are disabled
 * then; withdrawing works until a timeout moves the case.
 */
export function AfterSalesCaseView({
  afterSalesCase,
  label,
  pending,
  error,
  onAcceptOffer,
  onDeclineOffer,
  onEscalate,
  onWithdraw,
}: {
  afterSalesCase: AfterSalesCase;
  /** The order's name for people ("Order #<order number>"). */
  label: string;
  pending: AfterSalesCommand | undefined;
  error: string;
  onAcceptOffer: () => void;
  onDeclineOffer: () => void;
  onEscalate: (note: string) => Promise<boolean>;
  onWithdraw: () => Promise<boolean>;
}) {
  const now = useNow();
  const [showHistory, setShowHistory] = useState(false);
  const [escalating, setEscalating] = useState(false);
  const [note, setNote] = useState("");
  const [confirmingWithdraw, setConfirmingWithdraw] = useState(false);
  const historyId = useId();
  const noteId = useId();
  const { status, currency } = afterSalesCase;
  const open = AFTER_SALES_OPEN_STATUSES.has(status);
  const failed = refundFailed(afterSalesCase);
  const answerable =
    afterSalesCase.deadline_at !== null && timeLeft(afterSalesCase.deadline_at, now) !== null;
  const busy = pending !== undefined;
  const deadlineLabel = DEADLINE_LABELS[status];

  const submitEscalation = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    void onEscalate(note).then((done) => {
      if (done) {
        setEscalating(false);
        setNote("");
      }
    });
  };

  const amounts: [string, number | null][] = [
    ["Requested", afterSalesCase.requested_amount],
    ["Offered", afterSalesCase.offered_amount],
    ["Approved", afterSalesCase.approved_amount],
    ["Refunded", afterSalesCase.refunded_amount],
  ];

  return (
    <section className="after-sales" aria-label={`Refund request for ${label}`}>
      <div className="order-card__top">
        <h4>{afterSalesCase.attempt_no > 1 ? "Second refund request" : "Refund request"}</h4>
        <span className={`status-badge status-badge--${failed ? "FAILED" : status}`}>
          {caseStatusLabel(afterSalesCase)}
        </span>
      </div>
      {afterSalesCase.reason_code ? (
        <p className="quiet-copy">
          {AFTER_SALES_REASON_LABELS[afterSalesCase.reason_code]}
          {afterSalesCase.description ? `: ${afterSalesCase.description}` : ""}
        </p>
      ) : null}
      <ul>
        {afterSalesCase.lines.map((line) => (
          <li key={line.order_item_id}>
            {line.quantity} x {line.menu_item_name} · {formatMoney(line.amount, line.currency)}
          </li>
        ))}
      </ul>
      <dl className="after-sales__amounts">
        {amounts.map(([name, amount]) =>
          amount === null ? null : (
            <Fragment key={name}>
              <dt>{name}</dt>
              <dd>{formatMoney(amount, currency)}</dd>
            </Fragment>
          ),
        )}
      </dl>
      {open && afterSalesCase.deadline_at && deadlineLabel ? (
        <p>
          <Countdown deadline={afterSalesCase.deadline_at} label={deadlineLabel} />
        </p>
      ) : null}
      {afterSalesCase.merchant_note ? (
        <p>
          {afterSalesCase.merchant_decision === "REJECTED"
            ? "Restaurant's reason"
            : "Restaurant's note"}
          : {afterSalesCase.merchant_note}
        </p>
      ) : null}
      {afterSalesCase.admin_note ? <p>Platform's note: {afterSalesCase.admin_note}</p> : null}
      {afterSalesCase.resolution ? (
        <p>{AFTER_SALES_RESOLUTION_LABELS[afterSalesCase.resolution]}</p>
      ) : null}
      {afterSalesCase.close_reason ? (
        <p>Closed: {AFTER_SALES_CLOSE_REASON_LABELS[afterSalesCase.close_reason]}</p>
      ) : null}
      {afterSalesCase.refund ? (
        <p>
          Refund of {formatMoney(afterSalesCase.refund.amount, afterSalesCase.refund.currency)}:{" "}
          {REFUND_STATUS_LABELS[afterSalesCase.refund.status]}
        </p>
      ) : null}
      <Alert tone="neutral">{failed ? REFUND_FAILED_COPY : ""}</Alert>
      {confirmingWithdraw && open ? null : <Alert tone="danger">{error}</Alert>}

      <div className="after-sales__actions">
        {status === "COUNTER_OFFERED" && afterSalesCase.offered_amount !== null ? (
          <>
            <button
              className="primary-button"
              type="button"
              disabled={busy || !answerable}
              onClick={onAcceptOffer}
            >
              {pending === "accept-offer"
                ? "Accepting..."
                : `Accept ${formatMoney(afterSalesCase.offered_amount, currency)}`}
            </button>
            <button
              className="ghost-button"
              type="button"
              disabled={busy || !answerable}
              onClick={onDeclineOffer}
            >
              {pending === "decline-offer" ? "Declining..." : "Decline offer"}
            </button>
          </>
        ) : null}
        {status === "REJECTED" && !escalating ? (
          <button
            className="primary-button"
            type="button"
            disabled={busy || !answerable}
            onClick={() => setEscalating(true)}
          >
            Ask the platform to step in
          </button>
        ) : null}
        {open ? (
          <button
            className="ghost-button"
            type="button"
            disabled={busy}
            onClick={() => setConfirmingWithdraw(true)}
          >
            Withdraw request
          </button>
        ) : null}
        <button
          className="ghost-button"
          type="button"
          aria-expanded={showHistory}
          aria-controls={showHistory ? historyId : undefined}
          onClick={() => setShowHistory((shown) => !shown)}
        >
          {showHistory ? "Hide refund history" : "Refund history"}
        </button>
      </div>

      {status === "REJECTED" && escalating ? (
        <form
          className="stack-form after-sales-form"
          aria-label={`Ask the platform about ${label}`}
          onSubmit={submitEscalation}
          noValidate
        >
          <label htmlFor={noteId}>Note for the platform (optional)</label>
          <textarea
            id={noteId}
            value={note}
            maxLength={1000}
            rows={2}
            onChange={(event) => setNote(event.target.value)}
          />
          <div className="after-sales__actions">
            <button className="primary-button" type="submit" disabled={busy || !answerable}>
              {pending === "escalate" ? "Sending..." : "Send to the platform"}
            </button>
            <button
              className="ghost-button"
              type="button"
              disabled={busy}
              onClick={() => setEscalating(false)}
            >
              Back
            </button>
          </div>
        </form>
      ) : null}

      {showHistory ? (
        <AfterSalesHistory id={historyId} afterSalesCase={afterSalesCase} label={label} />
      ) : null}

      {confirmingWithdraw && open ? (
        <ConfirmDialog
          title="Withdraw this refund request?"
          confirmLabel="Withdraw"
          pendingLabel="Withdrawing..."
          cancelLabel="Keep request"
          pending={pending === "withdraw"}
          error={error}
          onConfirm={() => {
            void onWithdraw().then((done) => {
              if (done) {
                setConfirmingWithdraw(false);
              }
            });
          }}
          onCancel={() => setConfirmingWithdraw(false)}
        >
          <p>{withdrawalCopy(afterSalesCase)}</p>
        </ConfirmDialog>
      ) : null}
    </section>
  );
}
