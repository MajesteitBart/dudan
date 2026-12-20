// One explicitly approved enrollment per profile. Booper owns call identity, consent checks and billing limits.
const route = /^\/api\/sessions\/[\w-]{1,256}\/live(?:\/(cancel)|\/([a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})\/(heartbeat|reference|stop|end))?$/;

export function liveAction(method, path) {
  const match = route.exec(path);
  if (!match) return;
  if (method === "GET" && !match[1] && !match[2]) return "pending";
  if (method === "POST") return match[1] || match[3] || "start";
}

export function liveFeature(value, images) {
  if (value?.version !== 1 || value.transport !== "webrtc") return;
  const voices = Array.isArray(value.voices)
    ? value.voices.filter(id => typeof id === "string" && /^[a-z]{2,30}$/.test(id)).slice(0, 100) : [];
  return {
    ...(voices.length ? { voices } : {}),
    ...(voices.includes(value.default_voice) ? { default_voice: value.default_voice } : {}),
    version: 1, transport: "webrtc", agent: typeof value.agent === "string" ? value.agent.slice(0, 64) : "",
    video: images && value.video === true, screen: images && value.screen === true,
    confirmed_still: images && value.confirmed_still === true,
  };
}

export function validLive(action, body, key, images) {
  const only = (...names) => Object.keys(body).every(name => names.includes(name));
  const sources = ["front", "rear", "screen"];
  if (action === "start" || action === "cancel") {
    if (typeof key !== "string" || !/^[\w-]{16,128}$/.test(key)) return false;
    return action === "cancel" ? only() :
      only("start", "language", "sdp", "voice") &&
      (body.voice === undefined || (typeof body.voice === "string" && /^[a-z]{2,30}$/.test(body.voice))) &&
      body.start === true && ["nl", "en", "auto"].includes(body.language) &&
      typeof body.sdp === "string" && /^v=0\r?\n/.test(body.sdp);
  }
  if (key !== undefined) return false;
  switch (action) {
    case "end": return only();
    case "heartbeat":
      return only("sharing", "sharing_revision", "audio_active", "first_playout_ms") &&
        (body.sharing === "none" || sources.includes(body.sharing));
    case "stop": return only("work_id") && typeof body.work_id === "string" && /^[\w-]{1,256}$/.test(body.work_id);
    case "reference":
      return typeof body.reference_id === "string" && sources.includes(body.source) &&
        ((only("reference_id", "source", "without_image") && body.without_image === true) ||
         (images && only("reference_id", "source", "confirmed", "jpeg") &&
          body.confirmed === true && typeof body.jpeg === "string" && body.jpeg.startsWith("/9j/")));
    default: return false;
  }
}
