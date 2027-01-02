// Login and requests to the GraphQL server.

const STORAGE = "gateway-session"
// Without a storage, for example with blocked cookies, the login is only kept until the page is reloaded.
let session = null
try {
  session = JSON.parse(sessionStorage.getItem(STORAGE))
} catch {
  // Not available or not readable
}

const failure = (code, message) => Object.assign(Error(message), { code })

function store(value) {
  session = value
  try {
    if (value) sessionStorage.setItem(STORAGE, JSON.stringify(value))
    else sessionStorage.removeItem(STORAGE)
  } catch {
    // Not available
  }
}
export const user = () => session?.username
export const isAdmin = () => Boolean(session?.roles?.includes("admin"))
export const signOut = () => {
  if (session) request("../auth/logout", { method: "POST" }).catch(() => {})
  store(null)
}

async function request(path, { timeout = 15000, ...options } = {}) {
  const headers = { ...options.headers }
  if (session) headers.Authorization = "Bearer " + session.token
  try {
    return await fetch(path, {
      ...options,
      headers,
      redirect: "error",
      cache: "no-store",
      signal: AbortSignal.timeout(timeout),
    })
  } catch {
    throw failure("OFFLINE", "The gateway does not answer.")
  }
}
async function json(response) {
  try {
    return await response.json()
  } catch {
    throw failure("HTTP", "The gateway sent an answer that can not be read.")
  }
}
function keep(answer) {
  const lifetime = answer.expires_in * 1000
  store({
    token: answer.access_token,
    username: answer.username,
    roles: answer.roles,
    lifetime,
    expires: Date.now() + lifetime,
  })
}

/** Tells without a login if one is needed (authEnabled), and if administrators can change the configuration. */
export async function info() {
  const response = await request("info.json")
  if (!response.ok) throw failure("HTTP", "The gateway answered with the status " + response.status + ".")
  return json(response)
}

export async function signIn(username, password) {
  store(null)
  const response = await request("../auth/login", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ username, password }),
  })
  if ([400, 401, 403].includes(response.status)) throw failure("AUTH", "The user name or password is wrong.")
  if (!response.ok) throw failure("HTTP", "The login failed with the status " + response.status + ".")
  keep(await json(response))
}

let renewal = null
/** Gets a new token when less than half of the lifetime is left. */
export function renew() {
  if (!session || session.expires - Date.now() > session.lifetime / 2) return null
  renewal ??= (async () => {
    const before = session
    try {
      const response = await request("../auth/refresh", { method: "POST" })
      if (session !== before) return
      if (response.status === 401) throw failure("AUTH", "Your session has ended. Please sign in again.")
      if (response.ok) keep(await json(response))
    } catch (e) {
      // The old token is still good for a while, the next request tries it again.
      if (e.code === "AUTH") throw e
    } finally {
      renewal = null
    }
  })()
  return renewal
}

/** A request that needs the login. */
async function authorized(path, options, rejected = [401, 403]) {
  await renew()
  const response = await request(path, options)
  if (rejected.includes(response.status))
    throw failure("AUTH", session ? "Your session has ended. Please sign in again." : "")
  if (response.status === 503) throw failure("STARTING", "The gateway is starting.")
  if (response.status === 403) throw failure("DENIED", (await json(response)).message)
  if (!response.ok)
    throw Object.assign(failure("HTTP", "The gateway answered with the status " + response.status + "."), {
      status: response.status,
    })
  return json(response)
}
async function graphql(path, text, variables, timeout, rejected) {
  const { data, errors } = await authorized(
    path,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ query: text, variables }),
      timeout,
    },
    rejected
  )
  if (errors?.length) throw failure("QUERY", errors.map((e) => e.message).join("\n"))
  return data
}
export const query = (text, variables = {}, timeout) => graphql("../graphql", text, variables, timeout)

/** The same for the configuration, only for administrators. The status 403 is not the end of the session there. */
export const configure = (text, variables = {}, timeout) =>
  graphql("config", text, variables, timeout, [401])
export const configSchema = () => authorized("config/schema.json", {}, [401])
