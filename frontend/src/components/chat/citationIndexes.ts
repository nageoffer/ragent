import type { SourceRef } from "@/types";

/**
 * 收集本条回答里可渲染为角标的编号
 *
 * 正文出现过规范角标 `[N](#cite-N)`，就认为模型处于引用模式：此时把它漏写成
 * `[N]`、`【N】` 的兄弟角标一并补齐。
 *
 * 模型偶尔整篇只写纯文本角标（`[1][2]`、`【1】`）、没有任何规范链接：此时只要正文里
 * 的纯文本编号能与 sources 的编号对上，也进入引用模式，否则这些角标会被当成普通
 * 方括号文本，一个都点不开。没有 sources（引用功能关闭）或正文没有任何可对应的
 * 纯文本角标时仍返回空集合，避免把普通的 [1] 误升级成来源角标。
 */
export function resolveCitationIndexes(content: string, sources?: SourceRef[]) {
  const result = new Set<number>();
  for (const match of content.matchAll(/\[([1-9]\d*)\]\(#cite-\1\)/g)) {
    result.add(Number(match[1]));
  }

  if (result.size === 0) {
    const sourceIndexes = new Set<number>();
    sources?.forEach((source) => {
      if (typeof source.index === "number") sourceIndexes.add(source.index);
    });
    if (sourceIndexes.size === 0) return [];
    for (const match of content.matchAll(/\[([1-9]\d*)\](?!\()|【([1-9]\d*)】/g)) {
      const index = Number(match[1] ?? match[2]);
      if (sourceIndexes.has(index)) result.add(index);
    }
    if (result.size === 0) return [];
  }

  sources?.forEach((source) => {
    if (typeof source.index === "number") result.add(source.index);
  });
  return [...result];
}
