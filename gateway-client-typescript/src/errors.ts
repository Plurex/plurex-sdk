import { ConnectError } from "@connectrpc/connect";
import { type ErrorDetail, ErrorDetailSchema } from "./gen/common.v1.js";

/**
 * The codes an {@link ErrorDetail} carries, as listed in the contract's `errors.proto`. A code not listed here was
 * added after this client was built: handle it by the gRPC status it came with.
 */
export const ErrorCodes = {
  INVALID_REQUEST: "INVALID_REQUEST",
  VALIDATION_FAILED: "VALIDATION_FAILED",
  INVALID_CREDENTIAL: "INVALID_CREDENTIAL",
  NOT_SUPPORTED: "NOT_SUPPORTED",
  CREDENTIAL_REJECTED: "CREDENTIAL_REJECTED",
  ACCESS_DENIED: "ACCESS_DENIED",
  ACCOUNT_SUSPENDED: "ACCOUNT_SUSPENDED",
  NOT_FOUND: "NOT_FOUND",
  ORDER_NOT_FOUND: "ORDER_NOT_FOUND",
  DUPLICATE_CLIENT_ORDER_ID: "DUPLICATE_CLIENT_ORDER_ID",
  ORDER_ALREADY_CLOSED: "ORDER_ALREADY_CLOSED",
  INSUFFICIENT_FUNDS: "INSUFFICIENT_FUNDS",
  REJECTED: "REJECTED",
  CANCEL_ALL_FAILED: "CANCEL_ALL_FAILED",
  RATE_LIMITED: "RATE_LIMITED",
  SLOW_CONSUMER: "SLOW_CONSUMER",
  UNAVAILABLE: "UNAVAILABLE",
  VENUE_CLOSED_STREAM: "VENUE_CLOSED_STREAM",
  UPSTREAM_TIMEOUT: "UPSTREAM_TIMEOUT",
  UPSTREAM_FAILURE: "UPSTREAM_FAILURE",
  UNEXPECTED_ERROR: "UNEXPECTED_ERROR",
} as const;

/**
 * Reads the gateway's error from a failed call. It returns undefined if there is none, as with a network error, or if
 * what was thrown is not from a failed call.
 */
export function errorDetail(failed: unknown): ErrorDetail | undefined {
  return failed instanceof ConnectError ? failed.findDetails(ErrorDetailSchema)[0] : undefined;
}
