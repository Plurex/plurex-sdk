/**
 * Generates src/gen from the contract, in gateway-api/src/main/proto: the messages and services of each file, and a
 * module for each of the contract's packages that exports all of that package's files. A program imports the modules,
 * as `@plurex/sdk/execution/hosts/v1`.
 */

import { execFileSync } from "node:child_process";
import { readdirSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("..", import.meta.url));
const generated = join(root, "src/gen");

rmSync(generated, { recursive: true, force: true });
execFileSync("buf", ["generate"], { cwd: root, stdio: "inherit" });

const files = readdirSync(join(generated, "plurex"), { recursive: true, encoding: "utf8" });
const packages = Map.groupBy(
  // rules.proto holds what the contract's rules are written in, which a program has no use for.
  files.filter((file) => file.endsWith("_pb.ts") && !file.endsWith("rules_pb.ts")).sort(),
  (file) => file.split("/").slice(0, -1).join("."),
);
for (const [name, members] of packages) {
  const lines = members.map((file) => `export * from "./plurex/${file.replace(/\.ts$/, ".js")}";`);
  writeFileSync(join(generated, `${name}.ts`), `${lines.join("\n")}\n`);
}
