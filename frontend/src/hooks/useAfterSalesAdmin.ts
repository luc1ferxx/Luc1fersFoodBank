import { useCallback, useRef, useState } from "react";
import { createIdempotencyKey, hasErrorCode, isAbortError } from "../api/client";
import {
  type AfterSalesCase,
  type AfterSalesStatus,
  type ArbitrateAfterSalesRequest,
  type ArbitrationDecision,
  ERROR_CODES,
  type Refund,
} from "../api/dto";
import {
  arbitrateAfterSalesCase,
  getAdminAfterSalesCase,
  getAdminAfterSalesCases,
  getAdminRefunds,
  retryRefund as retryRefundRequest,
} from "../api/endpoints";
import { type CommandFailure, commandFailure } from "../lib/commandFailure";
import { errorCopy, formatMoney } from "../lib/format";
import { amountInputRule, isPartialAmount, parseAmountInput } from "../lib/forms";
import { AFTER_SALES_STATUS_LABELS } from "../lib/labels";
import { withEntry, withoutEntry } from "../lib/maps";
import { useLatestRequest } from "./useLatestRequest";

/** The longest arbitration note the backend accepts. */
export const ARBITRATION_NOTE_MAX = 1000;

interface Loaded<T> {
  data: T | null;
  loading: boolean;
  error: string;
}

const idle = <T>(): Loaded<T> => ({ data: null, loading: false, error: "" });

/**
 * The admin console's after-sales section (ADR 0002 section 12.4): the cases of one
 * status (the arbitration queue, IN_ARBITRATION, by default), the details of the
 * selected case with its history and its refund's last_error, the refunds the
 * executor gave up (FAILED), arbitration, and retrying a refund.
 *
 * Created at the top of AdminConsole, which stays mounted while another workspace is
 * shown. Arbitration keys are kept per case (slot `arbitrate:{case}`), so an
 * arbitration that failed is retried with the same Idempotency-Key for as long as its
 * payload (decision, amount, note) is unchanged, also after other cases were
 * arbitrated meanwhile; a changed payload gets a new key, and a success drops only
 * that case's key. A running arbitration and the last error are kept per case too, so
 * another case's form stays free and an answer that comes after a switch shows on the
 * case it was for. Reads are started by the section (`loadQueue`,
 * `loadRefunds`, `select`) and each list keeps only its newest read: a superseded
 * response, or one that started before an arbitration's result, is dropped. A refund
 * retry sends no key (the backend makes it idempotent by state).
 */
export function useAfterSalesAdmin() {
  const [status, setStatus] = useState<AfterSalesStatus>("IN_ARBITRATION");
  const [queue, setQueue] = useState<Loaded<AfterSalesCase[]>>(idle);
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [detail, setDetail] = useState<Loaded<AfterSalesCase>>(idle);
  const [refunds, setRefunds] = useState<Loaded<Refund[]>>(idle);
  const [arbitrating, setArbitrating] = useState<ReadonlyMap<number, ArbitrationDecision>>(
    new Map(),
  );
  const [arbitrateErrors, setArbitrateErrors] = useState<ReadonlyMap<number, CommandFailure>>(
    new Map(),
  );
  const [notice, setNotice] = useState("");
  const [retrying, setRetrying] = useState<ReadonlySet<number>>(new Set());
  const [refundFailure, setRefundFailure] = useState<{
    refundId: number;
    failure: CommandFailure;
  }>();
  // A refund that a read no longer lists as FAILED was retried after all: only a refusal (409) stays.
  // Forgotten, not just hidden: the refund may fail again.
  if (
    refundFailure?.failure.sentFrom &&
    !refunds.data?.some((refund) => refund.id === refundFailure.refundId)
  ) {
    setRefundFailure(undefined);
  }
  // The status of the list on screen, for the reads that keep it (`loadQueue()`).
  const statusRef = useRef<AfterSalesStatus>("IN_ARBITRATION");
  // The case whose details are on screen or loading, for the answers that may replace them.
  const selectedIdRef = useRef<number | null>(null);
  // The Idempotency-Key of each case's last arbitration that did not succeed, by slot.
  const arbitrateKeysRef = useRef(new Map<string, { payload: string; key: string }>());
  const nextQueueSignal = useLatestRequest();
  const nextDetailSignal = useLatestRequest();
  const nextRefundsSignal = useLatestRequest();

  const loadQueue = useCallback(
    (nextStatus: AfterSalesStatus = statusRef.current) => {
      const signal = nextQueueSignal();
      // A list of another status is not kept on screen while the new one loads.
      const sameStatus = nextStatus === statusRef.current;
      statusRef.current = nextStatus;
      setStatus(nextStatus);
      setQueue((current) => ({
        data: sameStatus ? current.data : null,
        loading: true,
        error: "",
      }));
      return getAdminAfterSalesCases({ status: nextStatus, signal })
        .then((cases) => {
          if (!signal.aborted) {
            setQueue({ data: cases, loading: false, error: "" });
          }
        })
        .catch((requestError: unknown) => {
          if (!signal.aborted && !isAbortError(requestError)) {
            setQueue((current) => ({
              data: current.data,
              loading: false,
              error: errorCopy(requestError, "Unable to load the refund requests."),
            }));
          }
        });
    },
    [nextQueueSignal],
  );

  const select = useCallback(
    (caseId: number) => {
      const signal = nextDetailSignal();
      const left = selectedIdRef.current;
      if (left !== null && left !== caseId) {
        // Its form comes back empty, so the error would describe inputs that are gone. A running
        // arbitration has none yet: its failure still lands on its case.
        setArbitrateErrors((errors) => withoutEntry(errors, left));
      }
      selectedIdRef.current = caseId;
      setSelectedId(caseId);
      setDetail((current) => ({
        data: current.data?.id === caseId ? current.data : null,
        loading: true,
        error: "",
      }));
      return getAdminAfterSalesCase(caseId, { signal })
        .then((loaded) => {
          if (!signal.aborted) {
            setDetail({ data: loaded, loading: false, error: "" });
          }
        })
        .catch((requestError: unknown) => {
          if (!signal.aborted && !isAbortError(requestError)) {
            setDetail((current) => ({
              data: current.data,
              loading: false,
              error: errorCopy(requestError, "Unable to load the refund request."),
            }));
          }
        });
    },
    [nextDetailSignal],
  );

  const loadRefunds = useCallback(() => {
    const signal = nextRefundsSignal();
    setRefunds((current) => ({ ...current, loading: true, error: "" }));
    return getAdminRefunds({ status: "FAILED", signal })
      .then((failed) => {
        if (!signal.aborted) {
          setRefunds({ data: failed, loading: false, error: "" });
        }
      })
      .catch((requestError: unknown) => {
        if (!signal.aborted && !isAbortError(requestError)) {
          setRefunds((current) => ({
            data: current.data,
            loading: false,
            error: errorCopy(requestError, "Unable to load the failed refunds."),
          }));
        }
      });
  }, [nextRefundsSignal]);

  /**
   * Shows a case an arbitration returned: in the details when that case is still the
   * selected one (over its read in flight, which may predate the decision; another
   * case's read is left alone), and in the list, which is read again since a read in
   * flight may predate the decision too and a decided case leaves the queue.
   */
  const applyCase = useCallback(
    (updated: AfterSalesCase) => {
      if (selectedIdRef.current === updated.id) {
        nextDetailSignal();
        setDetail({ data: updated, loading: false, error: "" });
      }
      setQueue((current) => ({
        ...current,
        data: current.data?.map((item) => (item.id === updated.id ? updated : item)) ?? null,
      }));
      void loadQueue();
    },
    [nextDetailSignal, loadQueue],
  );

  /**
   * Arbitrates `current`: FULL and REJECT send no amount, PARTIAL the typed one, which
   * must be more than zero and less than the requested amount. A note is required.
   * Returns whether the decision was taken.
   */
  const arbitrate = useCallback(
    async (
      current: AfterSalesCase,
      decision: ArbitrationDecision,
      amountInput: string,
      noteInput: string,
    ): Promise<boolean> => {
      const fail = (message: string, sentFrom: string | null = current.status) => {
        setArbitrateErrors((errors) => withEntry(errors, current.id, { message, sentFrom }));
        return false;
      };
      const note = noteInput.trim();
      if (!note) {
        return fail("Write a note for the customer and the restaurant.");
      }
      if (note.length > ARBITRATION_NOTE_MAX) {
        return fail(`Keep the note under ${ARBITRATION_NOTE_MAX} characters.`);
      }
      const body: ArbitrateAfterSalesRequest = { decision, note };
      if (decision === "PARTIAL") {
        const amount = parseAmountInput(amountInput, current.currency);
        if (amount === null || !isPartialAmount(amount, current.requested_amount)) {
          return fail(
            `Enter an amount more than 0 and less than ${formatMoney(current.requested_amount, current.currency)}, ${amountInputRule(current.currency)}.`,
          );
        }
        body.amount = amount;
      }

      const slot = `arbitrate:${current.id}`;
      const payload = `${decision}:${body.amount ?? ""}:${note}`;
      const stored = arbitrateKeysRef.current.get(slot);
      const key = stored?.payload === payload ? stored.key : createIdempotencyKey();
      arbitrateKeysRef.current.set(slot, { payload, key });
      setArbitrating((running) => withEntry(running, current.id, decision));
      setArbitrateErrors((errors) => withoutEntry(errors, current.id));
      setNotice("");

      try {
        const updated = await arbitrateAfterSalesCase(current.id, body, key);
        arbitrateKeysRef.current.delete(slot);
        applyCase(updated);
        setNotice(
          `Case #${updated.id} arbitrated: it is ${AFTER_SALES_STATUS_LABELS[updated.status]} now.`,
        );
        return true;
      } catch (requestError) {
        // The case moved on meanwhile (its deadline, a withdrawal): show it as it is now.
        if (hasErrorCode(requestError, ERROR_CODES.afterSalesStatusConflict)) {
          void loadQueue();
          if (selectedIdRef.current === current.id) {
            void select(current.id);
          }
        }
        const { message, sentFrom } = commandFailure(
          requestError,
          "Unable to arbitrate the refund request.",
          current.status,
        );
        return fail(message, sentFrom);
      } finally {
        setArbitrating((running) => withoutEntry(running, current.id));
      }
    },
    [applyCase, loadQueue, select],
  );

  /**
   * Moves a FAILED refund back to PENDING for the executor. A refund that is no longer
   * FAILED (409 REFUND_STATUS_CONFLICT) re-reads the list.
   */
  const retryRefund = useCallback(
    async (refund: Refund) => {
      setRetrying((current) => new Set(current).add(refund.id));
      setRefundFailure(undefined);
      setNotice("");
      try {
        const retried = await retryRefundRequest(refund.id);
        // Off the FAILED list at once; the re-read replaces a read that predates the retry.
        setRefunds((current) => ({
          ...current,
          data: current.data?.filter((item) => item.id !== retried.id) ?? null,
        }));
        void loadRefunds();
        setDetail((current) =>
          current.data?.refund?.id === retried.id
            ? { ...current, data: { ...current.data, refund: retried } }
            : current,
        );
        setNotice(`Refund #${retried.id} will be tried again.`);
      } catch (requestError) {
        // Above the list: a refund that is no longer FAILED leaves it on the re-read.
        setRefundFailure({
          refundId: refund.id,
          failure: commandFailure(requestError, "Unable to retry the refund.", "FAILED"),
        });
        if (hasErrorCode(requestError, ERROR_CODES.refundStatusConflict)) {
          void loadRefunds();
        }
      } finally {
        setRetrying((current) => {
          const next = new Set(current);
          next.delete(refund.id);
          return next;
        });
      }
    },
    [loadRefunds],
  );

  return {
    status,
    queue,
    selectedId,
    detail: detail.data?.id === selectedId ? detail : { ...detail, data: null },
    refunds,
    /** The decision being sent, by case id. */
    arbitrating,
    /**
     * The last failed arbitration by case id, for `failureCopy`; cleared when that case's next
     * arbitration starts or the admin leaves it.
     */
    arbitrateErrors,
    notice,
    retrying,
    refundError: refundFailure
      ? `Refund #${refundFailure.refundId}: ${refundFailure.failure.message}`
      : "",
    loadQueue,
    select,
    loadRefunds,
    arbitrate,
    retryRefund,
  };
}

export type AfterSalesAdmin = ReturnType<typeof useAfterSalesAdmin>;
