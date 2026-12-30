// What a program needs of the libraries beneath: the transport to a gateway, the error of a failed call, and the
// functions that make a message, read a time and write a message as JSON. They are here so that one package is all a program installs.
export { create, toJson } from "@bufbuild/protobuf";
export { timestampDate, timestampFromDate } from "@bufbuild/protobuf/wkt";
export { Code, ConnectError } from "@connectrpc/connect";
export { createGrpcTransport } from "@connectrpc/connect-node";
export { CREDENTIAL_METADATA_KEY, GatewayClient } from "./client.js";
export { type AccountCredential, ApiKeyCredential, PaperApiKeyCredential } from "./credentials.js";
export { ErrorCodes, errorDetail } from "./errors.js";
