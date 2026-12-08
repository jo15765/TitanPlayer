"use strict";

const fs = require("fs");
const path = require("path");

const SQL = fs.readFileSync(path.join(__dirname, "titan-schema.sql"), "utf8");

async function ensureTitanSchema(pool) {
  await pool.query(SQL);
}

module.exports = { ensureTitanSchema };
