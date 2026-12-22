import { ApiError } from "../api/client";
import { errorCopy } from "./format";

/** Why a card's last command failed, and the state it was sent from (null for a refusal). */
export interface CommandFailure {
  message: string;
  sentFrom: string | null;
}

export const commandFailure = (
  error: unknown,
  fallback: string,
  sentFrom: string,
): CommandFailure => ({
  message: errorCopy(error, fallback),
  sentFrom: error instanceof ApiError && error.status === 409 ? null : sentFrom,
});

/**
 * What a card in `state` shows of its last failed command. A refusal (409) stays true, so it stays;
 * another failure shows only in the state the command was sent from, since a read may show that
 * the command went through after all (its answer was lost). Where the state can come back, drop the
 * failure instead (`useAccounts`), or its message comes back too.
 */
export const failureCopy = (failure: CommandFailure | undefined, state: string): string =>
  failure && (failure.sentFrom === null || failure.sentFrom === state) ? failure.message : "";
