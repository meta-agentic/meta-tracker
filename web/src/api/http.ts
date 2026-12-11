import { ApiError, type Problem } from "./errors";
import { readProblem } from "./wire";

/**
 * The single place every request leaves the client.
 *
 * `Transport` is `fetch`'s shape rather than `fetch` itself, so the suite drives
 * the real client against a recorded transport with no server and no global
 * patching. It is also the seam VEC-35 needs: an `Authorization` header is added
 * by editing `buildHeaders` below, and no call site changes.
 */
export type Transport = (url: string, init: RequestInit) => Promise<Response>;

export interface HttpClientOptions {
  /** Absolute or root-relative, without a trailing slash. */
  baseUrl: string;
  timeoutMs: number;
  /** Defaults to the global `fetch`. */
  transport?: Transport;
}

export interface HttpClient {
  /** GETs `path` relative to the base URL and returns the parsed JSON body. */
  getJson(path: string, signal?: AbortSignal): Promise<unknown>;
  /**
   * Sends `body` as JSON with `method` and returns the parsed response body.
   * `ifMatch` is the version a write to an existing item is made against.
   */
  sendJson(method: "POST" | "PATCH", path: string, body: unknown, ifMatch?: number): Promise<unknown>;
  /** DELETEs `path`, made against version `ifMatch`; the answer carries no body. */
  sendDelete(path: string, ifMatch: number): Promise<void>;
}

function buildHeaders(extra: Record<string, string> = {}): HeadersInit {
  // VEC-35 adds the Authorization header here. Nothing else in the client
  // constructs headers, so that stays a one-line change.
  return { Accept: "application/json, application/problem+json", ...extra };
}

/** The problem+json body of a failed response, or null when it carries none. */
async function problemOf(response: Response): Promise<Problem | null> {
  const type = response.headers.get("content-type") ?? "";
  if (!type.toLowerCase().startsWith("application/problem+json")) return null;
  try {
    return readProblem(await response.json());
  } catch {
    return null;
  }
}

function defaultTransport(url: string, init: RequestInit): Promise<Response> {
  if (typeof fetch !== "function") {
    return Promise.reject(
      new ApiError("network", "no fetch implementation is available in this environment"),
    );
  }
  return fetch(url, init);
}

/**
 * Bounds the request and forwards an outer cancellation, without leaving a
 * timer behind: a caller that aborts mid-flight must not be woken later by this
 * request's timeout.
 */
function withTimeout(
  timeoutMs: number,
  outer: AbortSignal | undefined,
): { signal: AbortSignal; done: () => void; timedOut: () => boolean } {
  const controller = new AbortController();
  let expired = false;

  const timer = setTimeout(() => {
    expired = true;
    controller.abort();
  }, timeoutMs);

  const forward = () => controller.abort();
  if (outer) {
    if (outer.aborted) forward();
    else outer.addEventListener("abort", forward, { once: true });
  }

  return {
    signal: controller.signal,
    done: () => {
      clearTimeout(timer);
      outer?.removeEventListener("abort", forward);
    },
    timedOut: () => expired,
  };
}

export function createHttpClient(options: HttpClientOptions): HttpClient {
  const { baseUrl, timeoutMs } = options;
  const transport = options.transport ?? defaultTransport;

  async function request(
    method: string,
    path: string,
    init: RequestInit,
    signal?: AbortSignal,
    bodiless = false,
  ): Promise<unknown> {
      const url = `${baseUrl}${path}`;
      const bound = withTimeout(timeoutMs, signal);

      let response: Response;
      try {
        response = await transport(url, { ...init, method, signal: bound.signal });
      } catch (cause) {
        if (bound.timedOut()) {
          throw new ApiError("timeout", `${method} ${url} timed out after ${timeoutMs}ms`, {
            cause,
          });
        }
        // An outer abort is the caller's own decision, not a failure to report.
        if (signal?.aborted) throw cause;
        throw new ApiError("network", `${method} ${url} could not reach the server`, { cause });
      } finally {
        bound.done();
      }

      if (!response.ok) {
        const problem = await problemOf(response);
        // The problem's own sentence when there is one: it says what is wrong
        // ("workspace X does not exist"), where the status line only says that
        // something is.
        const message = problem
          ? `${problem.status} ${problem.title}${problem.detail ? `: ${problem.detail}` : ""}`
          : `${method} ${url} returned ${response.status} ${response.statusText}`.trimEnd();
        throw new ApiError("http", message, {
          status: response.status,
          problem: problem ?? undefined,
        });
      }

      if (bodiless) return undefined;
      try {
        return (await response.json()) as unknown;
      } catch (cause) {
        throw new ApiError("format", `${method} ${url} returned a body that is not JSON`, {
          cause,
        });
      }
  }

  return {
    getJson: (path, signal) => request("GET", path, { headers: buildHeaders() }, signal),
    sendJson: (method, path, body, ifMatch) =>
      request(method, path, {
        headers: buildHeaders({
          "Content-Type": "application/json",
          ...(ifMatch === undefined ? {} : { "If-Match": `"${ifMatch}"` }),
        }),
        body: JSON.stringify(body),
      }),
    sendDelete: async (path, ifMatch) => {
      await request("DELETE", path, { headers: buildHeaders({ "If-Match": `"${ifMatch}"` }) }, undefined, true);
    },
  };
}
