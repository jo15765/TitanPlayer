const crypto = require("crypto");

const rawKey = (process.env.ENCRYPTION_KEY || "").trim();
const encKey = rawKey.length === 64 ? Buffer.from(rawKey, "hex") : null;

function hashPassword(password) {
  const salt = crypto.randomBytes(16).toString("hex");
  const derived = crypto.scryptSync(password, salt, 64).toString("hex");
  return `scrypt$${salt}$${derived}`;
}

function verifyPassword(password, stored) {
  if (!stored || !stored.startsWith("scrypt$")) return false;
  const [, salt, expectedHex] = stored.split("$");
  if (!salt || !expectedHex) return false;
  const derived = crypto.scryptSync(password, salt, 64);
  const expected = Buffer.from(expectedHex, "hex");
  if (derived.length !== expected.length) return false;
  return crypto.timingSafeEqual(derived, expected);
}

function generateToken() {
  return crypto.randomBytes(32).toString("hex");
}

function hashToken(token) {
  return crypto.createHash("sha256").update(token).digest("hex");
}

function encryptSecret(plain) {
  if (!plain || !encKey) return plain || "";
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", encKey, iv);
  const encrypted = Buffer.concat([cipher.update(plain, "utf8"), cipher.final()]);
  const tag = cipher.getAuthTag();
  return `enc$${iv.toString("hex")}$${tag.toString("hex")}$${encrypted.toString("hex")}`;
}

function decryptSecret(value) {
  if (!value || !value.startsWith("enc$") || !encKey) return value || "";
  try {
    const [, ivHex, tagHex, dataHex] = value.split("$");
    const decipher = crypto.createDecipheriv("aes-256-gcm", encKey, Buffer.from(ivHex, "hex"));
    decipher.setAuthTag(Buffer.from(tagHex, "hex"));
    return Buffer.concat([decipher.update(Buffer.from(dataHex, "hex")), decipher.final()]).toString("utf8");
  } catch (_) {
    return "";
  }
}

module.exports = {
  encryptionEnabled: Boolean(encKey),
  hashPassword,
  verifyPassword,
  generateToken,
  hashToken,
  encryptSecret,
  decryptSecret
};
