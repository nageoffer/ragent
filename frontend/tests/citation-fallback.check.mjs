/** 行内角标编号收集：规范角标 / 整篇纯文本角标 / 无 sources 的普通方括号。 */
import assert from "node:assert/strict";
import { build } from "esbuild";
import { mkdirSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const outDir = resolve(root, ".output/citation-fallback");
mkdirSync(outDir, { recursive: true });

await build({
  entryPoints: [resolve(root, "src/components/chat/citationIndexes.ts")],
  outfile: resolve(outDir, "citationIndexes.mjs"),
  bundle: true,
  platform: "node",
  format: "esm",
  tsconfig: resolve(root, "tsconfig.app.json"),
  alias: { "@": resolve(root, "src") }
});
const { resolveCitationIndexes } = await import(
  pathToFileURL(resolve(outDir, "citationIndexes.mjs"))
);

const sources = [{ index: 1 }, { index: 2 }, { index: 3 }];

// 1. 规范角标在：照旧进入引用模式
assert.deepEqual(
  resolveCitationIndexes("答案。[1](#cite-1)", sources).sort(),
  [1, 2, 3]
);
// 2. 整篇只有纯文本角标 [1][2]：能对上 sources 编号，进入引用模式（以前返回空集合，前端点不开）
assert.deepEqual(
  resolveCitationIndexes("答案。[1][2]", sources).sort(),
  [1, 2, 3]
);
// 3. 中文方括号角标
assert.deepEqual(
  resolveCitationIndexes("答案。【1】", sources).sort(),
  [1, 2, 3]
);
// 4. 规范角标 + 兄弟纯文本角标
assert.deepEqual(
  resolveCitationIndexes("答案。[1](#cite-1) 补充 [2]", sources).sort(),
  [1, 2, 3]
);
// 5. 没有 sources（引用关闭）：纯文本不动
assert.deepEqual(resolveCitationIndexes("清单 [1][2]", undefined), []);
// 6. 纯文本编号对不上 sources：不误升级
assert.deepEqual(resolveCitationIndexes("清单 [9][8]", sources), []);
// 7. 没有角标：不进入引用模式
assert.deepEqual(resolveCitationIndexes("普通回答，没有任何编号。", sources), []);
// 8. 普通 Markdown 链接不算角标
assert.deepEqual(
  resolveCitationIndexes("[1](https://example.com)", sources),
  []
);
// 9. 规范链接编号不一致时不作为规范角标；纯文本里也没有对应编号时返回空
assert.deepEqual(
  resolveCitationIndexes("[7](#cite-1)", sources),
  []
);

console.log("citation-fallback check passed");
