import path from "node:path";
import { title, prefix as kind } from "./labels.mjs";

export function summarize(text) {
  var slug = path.basename(text.trim().replace(/\s+/g, "-"));
  return kind + ": " + slug;
}

export { title };
export default summarize;
