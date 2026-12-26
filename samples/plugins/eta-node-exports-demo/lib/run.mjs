import { kind, answer, moduleUrl } from "eta-exports-kit";
export async function run() {
  const feature = await import("eta-exports-kit/feature");
  const sum = await import("eta-exports-kit/utils/sum");
  return {
    kind: kind,
    answer: answer,
    url: moduleUrl(),
    feature: feature.feature,
    sum: sum.sum(2, 3)
  };
}
