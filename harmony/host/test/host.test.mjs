import test from "node:test";
import assert from "node:assert/strict";
import { parseLayout, formatLayout, RefBook, parseSelector } from "../layout.mjs";
import * as Sealed from "../sealed.mjs";
import { runScript } from "../script.mjs";
import crypto from "node:crypto";

const node = (attrs, children = []) => ({ attributes: { visible: "true", enabled: "true", opacity: "1.000000", ...attrs }, children });
const dump = (extra = []) => node({ bounds: "[0,0][1000,2000]" }, [
  node({ bundleName: "com.example.mail", bounds: "[0,0][1000,2000]", hashcode: "5:1", type: "WindowScene" }, [
    node({ type: "Column", bounds: "[0,0][1000,2000]", hashcode: "5:2" }, [
      node({ type: "Button", text: "Send", id: "send_btn", clickable: "true", bounds: "[100,100][300,200]", hashcode: "5:3" }),
      node({ type: "TextInput", hint: "To", focused: "true", bounds: "[0,300][1000,400]", hashcode: "5:4", clickable: "true" }),
      node({ type: "Row", clickable: "true", bounds: "[0,500][1000,600]", hashcode: "5:5" }, [
        node({ type: "Text", text: "Inbox", bounds: "[10,510][200,590]", hashcode: "5:6" }),
        node({ type: "Text", text: "12", bounds: "[900,510][990,590]", hashcode: "5:7" }),
      ]),
      node({ type: "Text", text: "hidden", bounds: "[0,700][100,800]", hashcode: "5:8", opacity: "0.000000" }),
      ...extra,
    ]),
  ]),
  node({ bundleName: "com.ohos.sceneboard", bounds: "[0,0][1000,80]", hashcode: "1:1", type: "WindowScene" }),
]);

test("renders a dump the way the Android app renders its tree", () => {
  const s = formatLayout(parseLayout(dump()), new RefBook());
  assert.equal(s.app, "com.example.mail");
  assert.equal(s.locked, false);
  assert.match(s.text, /^screen 1000x2000 · app com.example.mail/);
  assert.match(s.text, /\[e\d+\] button "Send" @200,150 #send_btn/);
  assert.match(s.text, /input hint="To" @500,350 \(focused\)/);
  assert.match(s.text, /button "Inbox · 12" @500,550/);
  assert.doesNotMatch(s.text, /hidden/);
});

test("refs stay with their element across snapshots", () => {
  const book = new RefBook();
  const a = formatLayout(parseLayout(dump()), book);
  const b = formatLayout(parseLayout(dump([node({ type: "Button", text: "New", clickable: "true", bounds: "[0,900][100,1000]", hashcode: "5:9" })])), book);
  const ref = (s, name) => [...s.refs].find(([, i]) => i.name === name)[0];
  assert.equal(ref(a, "Send"), ref(b, "Send"));
  assert.notEqual(a.signature, b.signature);
});

test("selectors", () => {
  const s = formatLayout(parseLayout(dump()), new RefBook());
  assert.equal(parseSelector("text=send")(s.refs).length, 1);
  assert.equal(parseSelector('text="send"')(s.refs).length, 0);
  assert.equal(parseSelector("id=send_btn")(s.refs).length, 1);
  assert.equal(parseSelector('role=button[name*="inbox"]')(s.refs).length, 1);
  assert.equal(parseSelector("role=button >> nth=-1")(s.refs)[0][1].name, "Inbox · 12");
  assert.throws(() => parseSelector("whatever"));
});

test("a lock screen is recognised", () => {
  const locked = node({ bounds: "[0,0][1000,2000]" }, [
    node({ bundleName: "com.ohos.sceneboard", bounds: "[0,0][1000,2000]", hashcode: "1:1" }, [node({ id: "ScreenLockRootComponent", bounds: "[0,0][1000,2000]" })]),
  ]);
  assert.equal(parseLayout(locked).locked, true);
});

test("sealed bodies open and refuse a replay", () => {
  const token = "pb_x";
  // Seal a request the way the SDK does: time ‖ packing ‖ body, no aad.
  const key = crypto.createHmac("sha256", token).update("miu-bridge e2e v1").digest();
  const nonce = crypto.randomBytes(12);
  const c = crypto.createCipheriv("aes-256-gcm", key, nonce);
  const t = Buffer.alloc(8); t.writeBigInt64BE(BigInt(Date.now()));
  const plain = Buffer.concat([t, Buffer.from([0]), Buffer.from('{"id":1}')]);
  const raw = "e1." + Buffer.concat([nonce, c.update(plain), c.final(), c.getAuthTag()]).toString("base64url");
  const opened = Sealed.open(token, raw);
  assert.equal(opened.body, '{"id":1}');
  assert.throws(() => Sealed.open(token, raw), Sealed.Stale);
  assert.equal(Sealed.open("pb_other", raw), null);
  assert.match(Sealed.seal(token, "x".repeat(5000), opened.nonce), /^e1\./);
});

test("scripts call tools and cannot reach the host", async () => {
  const r = await runScript("const s = call('phone_snapshot', {}); print(s.n); return typeof process", async () => ({ payload: { n: 7 } }));
  assert.equal(r.error, null);
  assert.equal(r.output, "7\nundefined\n");
  const t = await runScript("for(;;){}", async () => ({ payload: {} }), { timeoutMs: 500 });
  assert.equal(t.code, "timeout");
});

