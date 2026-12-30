/** Puts the repository's licence and notice beside the package, which must hold both. */

import { copyFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

for (const name of ["LICENSE", "NOTICE"]) {
  const from = fileURLToPath(new URL(`../../${name}`, import.meta.url));
  copyFileSync(from, fileURLToPath(new URL(`../${name}`, import.meta.url)));
}
