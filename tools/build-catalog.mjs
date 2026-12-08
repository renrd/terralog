#!/usr/bin/env node
/**
 * 从 PRTS「剧情一览」页面生成 App 内置的离线剧情目录。
 *
 *   node tools/build-catalog.mjs [prts-story.html] [输出路径]
 *
 * 输出结构（app/src/main/assets/catalog.json）：
 * {
 *   "version": 1,
 *   "source": "PRTS 剧情一览",
 *   "generatedAt": "2026-12-05",
 *   "categories": [
 *     { "name": "主线剧情一览", "chapters": [
 *       { "activity": "黑暗时代·上", "name": "主线", "stories": [
 *         { "pageTitle": "0-1 坍塌/BEG", "title": "0-1 坍塌", "key": "0-1 坍塌", "section": "BEG" }
 *       ]}
 *     ]}
 *   ]
 * }
 */

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_SRC = "D:/deepseek工作区/prts-story.html";
const DEFAULT_OUT = path.join(HERE, "..", "app", "src", "main", "assets", "catalog.json");

const src = process.argv[2] || DEFAULT_SRC;
const out = process.argv[3] || DEFAULT_OUT;

function decodeEntities(s) {
  return s
    .replace(/&#x([0-9a-fA-F]+);/g, (_, h) => String.fromCodePoint(parseInt(h, 16)))
    .replace(/&#(\d+);/g, (_, d) => String.fromCodePoint(parseInt(d, 10)))
    .replace(/&nbsp;/gi, " ")
    .replace(/&amp;/gi, "&")
    .replace(/&lt;/gi, "<")
    .replace(/&gt;/gi, ">")
    .replace(/&quot;/gi, '"')
    .replace(/&#39;/g, "'");
}

function stripTags(s) {
  return decodeEntities(s.replace(/<[^>]*>/g, " "))
    .replace(/\s+/g, " ")
    .trim();
}

/** 去掉标题末尾的「行动前/行动后 ...」章节后缀，用于展示阶段名。 */
function cleanStoryTitle(title) {
  return title.replace(/\s*(行动前|行动后)(\s+.*)?$/, "").trim();
}

function attr(attrs, name) {
  const m = attrs.match(new RegExp(`\\b${name}="([^"]*)"`));
  return m ? decodeEntities(m[1]) : "";
}

function parseTable(body, categoryName) {
  const chapters = [];
  const rows = [...body.matchAll(/<tr\b[^>]*>([\s\S]*?)<\/tr>/gi)];
  let currentGroup = "";

  for (let ri = 1; ri < rows.length; ri++) {
    const rowHtml = rows[ri][1];
    const cells = [...rowHtml.matchAll(/<(th|td)\b([^>]*)>([\s\S]*?)<\/\1>/gi)].map((m) => ({
      tag: m[1].toLowerCase(),
      attrs: m[2],
      text: stripTags(m[3]),
      html: m[3],
    }));
    const tds = cells.filter((c) => c.tag === "td");
    if (!tds.length) continue;
    const ths = cells.filter((c) => c.tag === "th");

    let activity = null;
    let leaf;
    if (ths.length === 0) {
      leaf = "未分类";
    } else if (ths.length === 1) {
      const text = ths[0].text;
      activity = currentGroup ? currentGroup : null;
      leaf = text || currentGroup || "未分类";
    } else {
      const first = ths[0].text;
      const last = ths[ths.length - 1].text;
      if (/\browspan=/.test(ths[0].attrs)) currentGroup = first;
      else currentGroup = "";
      activity = first || null;
      leaf = last || currentGroup || "未分类";
    }
    if (activity && activity === leaf) activity = null;

    const storyHtml = tds[tds.length - 1].html;
    const stories = [];
    for (const m of storyHtml.matchAll(/<a\b([^>]*)>([\s\S]*?)<\/a>/gi)) {
      const attrs = m[1];
      const href = attr(attrs, "href");
      if (!href.startsWith("/w/")) continue;
      let pageTitle = attr(attrs, "title");
      if (!pageTitle) {
        try {
          pageTitle = decodeURIComponent(href.slice(3));
        } catch {
          pageTitle = href.slice(3);
        }
      }
      pageTitle = pageTitle.replace(/\s+/g, " ").trim();
      if (!pageTitle) continue;
      const display = stripTags(m[2]);
      if (!display) continue;
      const slash = pageTitle.indexOf("/");
      stories.push({
        pageTitle,
        title: cleanStoryTitle(display) || display,
        key: slash >= 0 ? pageTitle.slice(0, slash) : pageTitle,
        section: slash >= 0 ? pageTitle.slice(slash + 1) : "",
      });
    }
    if (stories.length) chapters.push({ activity, name: leaf, stories });
  }
  return chapters;
}

function main() {
  const html = fs.readFileSync(src, "utf8");
  const tables = [...html.matchAll(/<table\b[^>]*class="wikitable[^"]*"[^>]*>([\s\S]*?)<\/table>/gi)];
  if (!tables.length) throw new Error("没有找到 table.wikitable，检查输入页面是否为 PRTS 剧情一览");

  const seen = new Set();
  const categories = [];
  let total = 0;

  for (const t of tables) {
    const body = t[1];
    const header = body.match(/<th\b[^>]*colspan=[^>]*>([\s\S]*?)<\/th>/i);
    const name = header ? stripTags(header[1]) : "";
    if (!name) continue;

    const chapters = [];
    for (const ch of parseTable(body, name)) {
      const unique = [];
      for (const s of ch.stories) {
        if (seen.has(s.pageTitle)) continue;
        seen.add(s.pageTitle);
        unique.push(s);
      }
      if (!unique.length) continue;
      total += unique.length;
      chapters.push({ activity: ch.activity, name: ch.name, stories: unique });
    }
    if (chapters.length) {
      categories.push({ name, chapters });
      console.log(`  ${name}: ${chapters.length} 章, ${chapters.reduce((n, c) => n + c.stories.length, 0)} 条`);
    }
  }

  const payload = {
    version: 1,
    source: "PRTS 剧情一览",
    generatedAt: new Date().toISOString().slice(0, 10),
    categories,
  };

  fs.mkdirSync(path.dirname(out), { recursive: true });
  fs.writeFileSync(out, JSON.stringify(payload), "utf8");
  console.log(`\n共 ${categories.length} 个分类, ${total} 条剧情`);
  console.log(`输出: ${out} (${(fs.statSync(out).size / 1024).toFixed(1)} KB)`);
}

main();
