// k6 for fc-catalog (CLAUDE.md §6). Every app launch fetches /v1/home: that's the hot path.
import http from "k6/http";
import { check } from "k6";
const BASE = __ENV.CATALOG_URL || "http://localhost:8097";
export const options = {
  scenarios: { smoke: { executor: "constant-vus", vus: 20, duration: __ENV.DURATION || "1m" } },
  thresholds: { http_req_failed: ["rate<0.01"], checks: ["rate>0.99"] }, // latency thresholds come from measured baselines
  summaryTrendStats: ["avg", "med", "p(95)", "p(99)", "max"],
};
export default function () {
  const r = http.get(`${BASE}/v1/home`);
  check(r, { "200": (x) => x.status === 200, "has rails": (x) => x.json("rails").length > 0 });
}
