import { sign } from "node:crypto";

// FCM HTTP v1. The caller owns the service-account file and never passes it to the edge or the phone.
export function firebaseSender({ project_id, client_email, private_key }, request = fetch) {
  if (!/^[a-z][a-z0-9-]+$/.test(project_id ?? "") || !client_email || !private_key) {
    throw new Error("Missing Firebase service account fields");
  }
  const oauth = "https://oauth2.googleapis.com/token";
  const encode = obj => Buffer.from(JSON.stringify(obj)).toString("base64url");
  let access, expires = 0;
  return async (token, wake) => {
    const now = Math.floor(Date.now() / 1000);
    if (now >= expires) {
      const claims = {
        iss: client_email, aud: oauth, iat: now, exp: now + 3600,
        scope: "https://www.googleapis.com/auth/firebase.messaging",
      };
      const signed = encode({ alg: "RS256", typ: "JWT" }) + "." + encode(claims);
      const signature = sign("RSA-SHA256", Buffer.from(signed), private_key).toString("base64url");
      const response = await request(oauth, {
        method: "POST", redirect: "error", signal: AbortSignal.timeout(10000),
        body: new URLSearchParams({
          grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion: signed + "." + signature,
        }),
      });
      if (!response.ok) throw new Error("Firebase authorization failed");
      const grant = await response.json();
      if (!grant.access_token) throw new Error("Missing access token");
      access = grant.access_token;
      expires = now + grant.expires_in - 60;
    }
    const result = await request("https://fcm.googleapis.com/v1/projects/" + project_id + "/messages:send", {
      method: "POST", redirect: "error", signal: AbortSignal.timeout(10000),
      headers: { authorization: "Bearer " + access, "content-type": "application/json" },
      body: JSON.stringify({ message: { token, data: { v: "1", w: wake }, android: { priority: "HIGH", ttl: "86400s" } } }),
    });
    if (result.ok) {
      await result.body?.cancel();
      return "sent";
    }
    if (result.status === 401) expires = 0;
    const failure = await result.json();
    if (failure.error?.details?.some(item => item.errorCode === "UNREGISTERED")) return "revoked";
    throw new Error("Firebase delivery failed");
  };
}
