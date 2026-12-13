const state = {
  sessionId: null,
  eventSource: null,
  step: 0,
  loggedInAs: null,
  /** Survives step remounts that recreate #chatMessages. */
  chatHistory: []
};

const $ = (id) => document.getElementById(id);

const STEPS = [
  {
    id: 0,
    member: "M1",
    title: "Server ports",
    talk: "One JVM, three services: NIO chat, file workers, UDP discovery.",
    handoff: "",
    render: renderPortsStep
  },
  {
    id: 1,
    member: "M2",
    title: "Network interfaces",
    talk: "Local NIC diagnostics before we connect.",
    handoff: "",
    render: renderNetInfoStep
  },
  {
    id: 2,
    member: "M3",
    title: "UDP discovery",
    talk: "UDP DISCOVER → unicast SERVER ports; host from reply source.",
    handoff: "Handoff to M5: Now we authenticate…",
    render: renderDiscoveryStep
  },
  {
    id: 3,
    member: "M5",
    title: "Login and roles",
    talk: "Roles assigned at AUTH.",
    handoff: "Handoff to M1: Chat uses the selector…",
    render: renderLoginStep
  },
  {
    id: 4,
    member: "M1",
    title: "Broadcast and LIST",
    talk: "One selector thread; length-prefixed frames; broadcast + LIST.",
    handoff: "",
    render: renderChatStep
  },
  {
    id: 5,
    member: "M5",
    title: "Private message",
    talk: "Private delivery for intranet roles; EXTERNAL is blocked later.",
    handoff: "Handoff to M4: Files use a separate TCP data plane…",
    render: renderPrivateStep
  },
  {
    id: 6,
    member: "M4",
    title: "File upload and download",
    talk: "FileChannel stream, .part then move; chat only issued the token.",
    handoff: "Handoff to M5: Who may transfer?",
    render: renderFilesStep
  },
  {
    id: 7,
    member: "M5",
    title: "EXTERNAL denied",
    talk: "Dispatcher + role matrix; no grant → M4 never gets a valid token.",
    handoff: "",
    render: renderExternalStep
  },
  {
    id: 8,
    member: "M4 + M5",
    title: "Token once + close",
    talk: "Redeem removes the token once. Control plane + data plane + discovery, verified by automated tests.",
    handoff: "",
    render: renderCloseStep
  }
];

function toast(text) {
  const el = $("toast");
  el.textContent = text;
  el.classList.add("show");
  setTimeout(() => el.classList.remove("show"), 2800);
}

function escapeHtml(text) {
  return String(text).replace(/[&<>"']/g, (char) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  }[char]));
}

function logProtocol(direction, text) {
  const line = document.createElement("div");
  line.className = "console-line";
  line.innerHTML = `<span class="${direction}">${direction === "send" ? "TX" : "RX"}</span>  ${escapeHtml(text)}`;
  $("consoleOutput").appendChild(line);
  $("consoleOutput").scrollTop = $("consoleOutput").scrollHeight;
}

async function api(path, options = {}) {
  const response = await fetch(path, options);
  const type = response.headers.get("content-type") || "";
  const body = type.includes("application/json") ? await response.json() : await response.text();
  if (!response.ok) {
    throw new Error((body && (body.message || body.error)) || `HTTP ${response.status}`);
  }
  return body;
}

async function refreshHealth() {
  try {
    const health = await api("/api/health");
    $("portChat").textContent = health.chat.port;
    $("portFile").textContent = health.file.port;
    $("portDiscovery").textContent = health.discovery.port;
    $("portDashboard").textContent = health.dashboard.port;
    $("backendStatus").textContent = "Backend live";
    $("backendStatus").className = "backend-status live";
    const portsLive = $("portsLive");
    if (portsLive) {
      portsLive.innerHTML = `
        <p><span class="pill ok">chat ${health.chat.port}</span>
        <span class="pill ok">file ${health.file.port}</span>
        <span class="pill ok">udp ${health.discovery.port}</span>
        <span class="pill ok">http ${health.dashboard.port}</span></p>`;
    }
  } catch (error) {
    $("backendStatus").textContent = "Backend unavailable";
    $("backendStatus").className = "backend-status down";
    toast(error.message);
  }
}

function ensureChatBox() {
  return `<div class="chat-box" id="chatMessages"></div>`;
}

/** Re-paint #chatMessages from state after a step remounts the empty shell. */
function restoreChatHistory() {
  const box = $("chatMessages");
  if (!box) return;
  box.replaceChildren();
  for (const entry of state.chatHistory) {
    const line = document.createElement("p");
    line.className = `chat-line ${entry.kind}`;
    line.textContent = entry.text;
    box.appendChild(line);
  }
  box.scrollTop = box.scrollHeight;
}

function appendChat(text, kind = "server") {
  state.chatHistory.push({ text: String(text), kind });
  const box = $("chatMessages");
  if (!box) return;
  const line = document.createElement("p");
  line.className = `chat-line ${kind}`;
  line.textContent = text;
  box.appendChild(line);
  box.scrollTop = box.scrollHeight;
}

async function connectAs(user, pass) {
  if (state.sessionId) {
    try {
      await api(`/api/chat/sessions/${state.sessionId}`, { method: "DELETE" });
    } catch (_) { /* ignore */ }
    if (state.eventSource) state.eventSource.close();
  }
  const created = await api("/api/chat/sessions", { method: "POST" });
  if (!created || !created.id) {
    throw new Error("Chat session create failed: missing id");
  }
  state.sessionId = created.id;
  state.chatHistory = [];
  state.eventSource = new EventSource(`/api/chat/sessions/${state.sessionId}/events`);
  state.eventSource.onmessage = (event) => {
    let frame;
    try { frame = JSON.parse(event.data); } catch { frame = event.data; }
    appendChat(frame, "server");
    logProtocol("receive", frame);
  };
  appendChat("Session opened", "server");
  await sendFrame(`AUTH ${user} ${pass}`);
  state.loggedInAs = user;
}

async function sendFrame(frame) {
  if (!state.sessionId) {
    toast("Open a chat session first");
    return;
  }
  try {
    const data = await api(`/api/chat/sessions/${state.sessionId}/frames`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ frame })
    });
    logProtocol("send", frame);
    appendChat(frame, "out");
    (data.responses || []).forEach((response) => {
      appendChat(response, "server");
      logProtocol("receive", response);
    });
    return data.responses || [];
  } catch (error) {
    toast(error.message);
    logProtocol("receive", `ERR ${error.message}`);
    appendChat(error.message, "server");
    return [];
  }
}

function renderPortsStep(root) {
  root.innerHTML = `
    <h2>Point at the live ports</h2>
    <p class="hint">M1 speaks. Keep this strip visible on the projector while the server terminal stays open.</p>
    <div id="portsLive"></div>
    <div class="row" style="margin-top:16px">
      <button type="button" class="btn primary" id="stepRefreshPorts">Refresh ports</button>
      <button type="button" class="btn ghost" id="stepRunSmoke">Run automated smoke demo</button>
    </div>
    <p class="hint">Smoke demo exercises discovery, auth, upload, download, and checksum through the real backend.</p>`;
  $("stepRefreshPorts").onclick = refreshHealth;
  $("stepRunSmoke").onclick = runDemo;
  refreshHealth();
}

function renderNetInfoStep(root) {
  root.innerHTML = `
    <h2>Show local IP and MAC</h2>
    <p class="hint">M2 speaks. Same evidence as console <code>/info</code>.</p>
    <div class="row">
      <button type="button" class="btn primary" id="inspectNetBtn">Inspect interfaces</button>
    </div>
    <pre class="code-box" id="netInfoBox">Not inspected yet.</pre>`;
  $("inspectNetBtn").onclick = async () => {
    $("netInfoBox").textContent = "Inspecting…";
    try {
      const data = await api("/api/netinfo");
      $("netInfoBox").textContent = data.text || "No interfaces returned.";
    } catch (error) {
      $("netInfoBox").textContent = error.message;
    }
  };
}

function renderDiscoveryStep(root) {
  root.innerHTML = `
    <h2>Discover the server on the LAN</h2>
    <p class="hint">M3 speaks. If campus Wi-Fi blocks broadcast, say so and continue with loopback — do not debug live.</p>
    <div class="row">
      <button type="button" class="btn primary" id="discoverBtn">Run UDP discovery</button>
    </div>
    <pre class="code-box" id="discoveryBox">No discovery run yet.</pre>`;
  $("discoverBtn").onclick = async () => {
    $("discoveryBox").textContent = "Searching…";
    try {
      const data = await api("/api/discovery", { method: "POST" });
      $("discoveryBox").textContent = data.found
        ? JSON.stringify(data, null, 2)
        : "No server found in the discovery window. Fallback: ClientMain 127.0.0.1:5000";
    } catch (error) {
      $("discoveryBox").textContent = error.message;
    }
  };
}

function renderLoginStep(root) {
  root.innerHTML = `
    <h2>Authenticate alice and bob</h2>
    <p class="hint">M5 speaks. Dashboard holds one live session — log in as alice here; bob can stay on a console client for JOIN evidence.</p>
    <div class="grid-2">
      <div class="stack">
        <button type="button" class="btn primary" id="loginAliceBtn">Login alice / STUDENT</button>
        <button type="button" class="btn ghost" id="loginBobBtn">Login bob / LECTURER</button>
        <p class="hint">Current session: <strong id="sessionUser">${state.loggedInAs || "none"}</strong></p>
      </div>
      ${ensureChatBox()}
    </div>`;
  $("loginAliceBtn").onclick = async () => {
    try {
      await connectAs("alice", "pw1");
      $("sessionUser").textContent = "alice (STUDENT)";
      toast("Logged in as alice");
    } catch (error) { toast(error.message); }
  };
  $("loginBobBtn").onclick = async () => {
    try {
      await connectAs("bob", "pw2");
      $("sessionUser").textContent = "bob (LECTURER)";
      toast("Logged in as bob");
    } catch (error) { toast(error.message); }
  };
  restoreChatHistory();
}

function renderChatStep(root) {
  root.innerHTML = `
    <h2>Broadcast and LIST</h2>
    <p class="hint">M1 speaks. Send a campus message, then LIST online users.</p>
    <div class="row">
      <input id="broadcastInput" value="Hello campus" style="flex:1;min-width:180px">
      <button type="button" class="btn primary" id="broadcastBtn">Send broadcast</button>
      <button type="button" class="btn ghost" id="listBtn">LIST</button>
      <button type="button" class="btn ghost" id="pingBtn">PING</button>
    </div>
    ${ensureChatBox()}
    <p class="hint">Need a session first (step 3). If empty, go back and login as alice.</p>`;
  $("broadcastBtn").onclick = () => {
    const text = $("broadcastInput").value.trim() || "Hello campus";
    // Wire protocol requires the MSG verb (console client adds this for plain text).
    const frame = text.toUpperCase().startsWith("MSG ") ? text : `MSG ${text}`;
    sendFrame(frame);
  };
  $("listBtn").onclick = () => sendFrame("LIST");
  $("pingBtn").onclick = () => sendFrame("PING");
  restoreChatHistory();
}

function renderPrivateStep(root) {
  root.innerHTML = `
    <h2>Private message</h2>
    <p class="hint">M5 speaks. Prefer alice → bob. Bob must be online (second console: <code>/login bob pw2</code>) or you get <code>ERR NO_SUCH_USER</code>.</p>
    <div class="row">
      <input id="pmUser" value="bob" style="width:140px">
      <input id="pmText" value="Secret lab note" style="flex:1;min-width:180px">
      <button type="button" class="btn primary" id="pmBtn">Send PRIVATE</button>
    </div>
    ${ensureChatBox()}
    <p class="hint">Optional M1 beat after this: kill a console client and show LEAVE on the peer.</p>`;
  $("pmBtn").onclick = () =>
    sendFrame(`PRIVATE ${$("pmUser").value.trim()} ${$("pmText").value.trim()}`);
  restoreChatHistory();
}

function renderFilesStep(root) {
  root.innerHTML = `
    <h2>TCP 5001 upload and download</h2>
    <p class="hint">M4 speaks. Stay logged in as alice or bob. File bytes leave the chat selector.</p>
    <div class="grid-2">
      <div class="stack">
        <div class="field">
          <span>Upload file</span>
          <input type="file" id="fileInput">
        </div>
        <button type="button" class="btn primary" id="uploadBtn">Upload on file port</button>
        <div class="field">
          <span>Download by name</span>
          <input id="downloadName" placeholder="sample.bin">
        </div>
        <button type="button" class="btn ghost" id="downloadBtn">Download</button>
      </div>
      <div>
        <div class="row">
          <strong>Stored files</strong>
          <button type="button" class="btn ghost" id="refreshFilesBtn">Refresh</button>
        </div>
        <div class="file-box" id="fileList"></div>
      </div>
    </div>`;
  $("uploadBtn").onclick = uploadFile;
  $("downloadBtn").onclick = () => downloadFile($("downloadName").value.trim());
  $("refreshFilesBtn").onclick = refreshFiles;
  $("fileList").onclick = (event) => {
    const button = event.target.closest("[data-download]");
    if (button) downloadFile(button.dataset.download);
  };
  refreshFiles();
}

function renderExternalStep(root) {
  root.innerHTML = `
    <h2>EXTERNAL restrictions</h2>
    <p class="hint">M5 speaks. Switch session to partner, then attempt private chat and upload.</p>
    <div class="row">
      <button type="button" class="btn danger" id="loginPartnerBtn">Login partner / EXTERNAL</button>
      <button type="button" class="btn ghost" id="denyPmBtn">Try PRIVATE</button>
      <button type="button" class="btn ghost" id="denyPutBtn">Try FILE_PUT</button>
    </div>
    ${ensureChatBox()}
    <p class="hint">Expect <span class="pill bad">ERR ACCESS_DENIED</span> for both attempts.</p>`;
  $("loginPartnerBtn").onclick = async () => {
    try {
      await connectAs("partner", "pw3");
      toast("Logged in as partner");
    } catch (error) { toast(error.message); }
  };
  $("denyPmBtn").onclick = () => sendFrame("PRIVATE alice hello from external");
  $("denyPutBtn").onclick = () => sendFrame("FILE_PUT 12 denied.txt");
  restoreChatHistory();
}

function renderCloseStep(root) {
  root.innerHTML = `
    <h2>Single-use token and wrap-up</h2>
    <p class="hint">M4 + M5 speak briefly, then M1 closes. Replay is proven in tests; smoke demo re-checks checksums.</p>
    <div class="stack">
      <button type="button" class="btn primary" id="closeDemoBtn">Run checksum smoke demo</button>
      <pre class="code-box" id="closeDemoBox">Not run yet.</pre>
      <p class="hint">Closing line (M1): control plane (chat) + data plane (files) + discovery (UDP), covered by automated verify.</p>
    </div>`;
  $("closeDemoBtn").onclick = async () => {
    $("closeDemoBox").textContent = "Running…";
    try {
      const data = await api("/api/demo/run", { method: "POST" });
      $("closeDemoBox").textContent = (data.steps || []).join("\n");
      logProtocol("receive", "DEMO " + (data.steps || []).join(" -> "));
      toast(data.status === "passed" ? "Smoke demo passed" : "Smoke demo finished with errors");
      refreshFiles();
    } catch (error) {
      $("closeDemoBox").textContent = error.message;
    }
  };
}

async function uploadFile() {
  if (!state.sessionId) return toast("Login in step 3 first");
  const input = $("fileInput");
  if (!input.files.length) return toast("Choose a file");
  const form = new FormData();
  form.append("sessionId", state.sessionId);
  form.append("file", input.files[0]);
  try {
    const data = await api("/api/files/upload", { method: "POST", body: form });
    logProtocol("receive", `UPLOAD ${data.name} ${data.size} bytes`);
    toast("Upload complete");
    if ($("downloadName")) $("downloadName").value = data.name;
    refreshFiles();
  } catch (error) {
    logProtocol("receive", `ERR ${error.message}`);
    toast(error.message);
  }
}

async function downloadFile(name) {
  if (!name) return toast("Enter a file name");
  if (!state.sessionId) return toast("Login in step 3 first");
  try {
    const response = await fetch(`/api/files/${encodeURIComponent(name)}?sessionId=${encodeURIComponent(state.sessionId)}`);
    if (!response.ok) throw new Error((await response.json()).error || "Download failed");
    const blob = await response.blob();
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = name;
    link.click();
    URL.revokeObjectURL(url);
    toast("Download complete");
  } catch (error) {
    toast(error.message);
  }
}

async function refreshFiles() {
  const list = $("fileList");
  if (!list) return;
  try {
    const data = await api("/api/files");
    list.innerHTML = data.files.length
      ? data.files.map((name) =>
        `<div class="file-row"><span>${escapeHtml(name)}</span><button type="button" data-download="${escapeHtml(name)}">Download</button></div>`).join("")
      : "No uploaded files yet.";
  } catch (error) {
    list.textContent = error.message;
  }
}

async function runDemo() {
  toast("Running smoke demo…");
  try {
    const data = await api("/api/demo/run", { method: "POST" });
    logProtocol("receive", "DEMO " + (data.steps || []).join(" -> "));
    toast(data.status === "passed" ? "Smoke demo passed" : "Completed with errors");
    refreshFiles();
  } catch (error) {
    toast(error.message);
  }
}

function buildRail() {
  $("stepList").innerHTML = STEPS.map((step) => `
    <li>
      <button type="button" data-step="${step.id}" class="${step.id === state.step ? "active" : ""} ${step.id < state.step ? "done" : ""}">
        <span class="idx">${String(step.id).padStart(2, "0")}</span>
        <span class="meta">
          <strong>${escapeHtml(step.title)}</strong>
          <span>${escapeHtml(step.member)}</span>
        </span>
      </button>
    </li>`).join("");

  $("stepList").onclick = (event) => {
    const button = event.target.closest("[data-step]");
    if (!button) return;
    goToStep(Number(button.dataset.step));
  };
}

function goToStep(index) {
  state.step = Math.max(0, Math.min(STEPS.length - 1, index));
  const step = STEPS[state.step];
  $("stepKicker").textContent = `Step ${step.id}`;
  $("stepTitle").textContent = step.title;
  $("stepSpeaker").textContent = `Narrator: ${step.member}`;
  $("talkLine").textContent = step.talk;
  const handoff = $("handoffLine");
  if (step.handoff) {
    handoff.hidden = false;
    handoff.textContent = step.handoff;
  } else {
    handoff.hidden = true;
    handoff.textContent = "";
  }
  $("prevBtn").disabled = state.step === 0;
  $("nextBtn").textContent = state.step === STEPS.length - 1 ? "Done" : "Next step";
  buildRail();
  const panel = $("actionPanel");
  panel.innerHTML = "";
  step.render(panel);
}

$("prevBtn").addEventListener("click", () => goToStep(state.step - 1));
$("nextBtn").addEventListener("click", () => {
  if (state.step >= STEPS.length - 1) {
    toast("Demo flow complete");
    return;
  }
  goToStep(state.step + 1);
});
$("resetDemoBtn").addEventListener("click", () => goToStep(0));
$("refreshBtn").addEventListener("click", refreshHealth);
$("clearConsoleBtn").addEventListener("click", () => { $("consoleOutput").textContent = ""; });

refreshHealth();
goToStep(0);
