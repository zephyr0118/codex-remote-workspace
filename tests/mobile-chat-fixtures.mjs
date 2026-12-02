const fence = "```";

const whitespace = [
  "空格验收：中文 API  beta \n  joins  here  \nexplicit break",
  "slash line\\\nnext line",
  "> 第一段引用\n> 接续行\n>\n> 第二段引用",
  "非断行空格 left\u00a0right，中文全角空格 left\u3000right 和 emoji 🙂。",
  "WHITESPACE-QA-END",
].join("\n\n");

const rich = [
  "富文本验收\n=====",
  "行内 **粗体**、*斜体*、~~删除~~、`src/Demo.kt:1`。",
  "- [x] 父任务\n  续行合并\n  - [ ] 子任务\n- 收尾任务",
  "  " + fence + "kotlin\n    val first = 1\n\n    val last = 2\n  " + fence,
  "| Key | Value |\n| --- | ---: |\n| first |\n| second | `a|b` | excess |\n| third | line<br/>two |",
  "RICH-QA-END",
].join("\n\n");

const table = [
  "| ID | Status | Detail |",
  "| --- | :---: | --- |",
  ...Array.from({ length: 22 }, (_, index) =>
    `| QA-ROW-${index + 1} | ok | item-${index + 1} |`),
  "",
  "TABLE-QA-END",
].join("\n");

const reader = [
  fence + "kotlin",
  ...Array.from({ length: 145 }, (_, index) => {
    const line = index + 1;
    if (line === 31) return 'val early = "reader-match-early"';
    if (line === 64) return "// " + "中文".repeat(42) + "  WIDE-SUFFIX-VERIFY";
    if (line === 109) return 'val late = "reader-match-late"';
    return 'val line' + line + ' = "reader fixture"';
  }),
  fence,
  "",
  "CODE-READER-QA-END",
].join("\n");

const readingPosition = [
  ...Array.from({ length: 28 }, (_, index) => {
    const heading = `## READ-BOOKMARK-${index + 1}`;
    const paragraph = "这一节包含足够长的正文。在切换标签后，应当继续显示之前阅读的段落。".repeat(9);
    return `${heading}\n\n${paragraph}`;
  }),
  "READ-POSITION-END",
].join("\n\n");

// A long-running local model fixture used by the emulator frame and memory check.
function streamingBudgetChunks(count = 5_000) {
  const sections = ["STREAM-BUDGET-START"];
  for (let index = 1; index <= 360; index++) {
    sections.push(
      `### 流式验收第 ${index} 节`,
      "这段文本用于确认长会话仍可流畅滚动。**中文**、Latin  words、标点与换行应与桌面输出一致。".repeat(2),
      "- 解析 `src/Demo.kt:1` 的代码引用。\n- 保留两处  空格，支持逐步输出。",
    );
    if (index % 12 === 0) {
      sections.push([fence + "kotlin", "val first = 1", "", "val last = 2", fence].join("\n"));
    }
  }
  sections.push("STREAM-BUDGET-END");
  const characters = [...sections.join("\n\n")];
  return Array.from({ length: count }, (_, index) =>
    characters.slice(Math.floor(index * characters.length / count), Math.floor((index + 1) * characters.length / count)).join(""));
}

const examples = new Map([
  ["preview-format-whitespace", { text: whitespace, intervalMs: 38 }],
  ["preview-format-rich", { text: rich, intervalMs: 30 }],
  ["preview-format-windows-file-link", {
    text: "可以使用下方的安装包。\n\n[本机已校验的 Windows 3.1.7 安装包](/C:/Users/QA/AppData/Local/CodexRemoteBuild/bridge-317/codex-remote-windows-v3.1.7.zip)\n\nFILE-LINK-QA-END",
    intervalMs: 35,
  }],
  ["preview-format-table", { text: table, intervalMs: 20 }],
  ["preview-format-reader", { chunks: reader.match(/.{1,240}/gsu) ?? [reader], intervalMs: 35 }],
  ["preview-format-reading-position", { chunks: readingPosition.match(/.{1,240}/gsu), intervalMs: 35 }],
  ["preview-format-stop", { text: "STOP-QA-START\n\n" + "可中断的长回复。\n\n".repeat(200), intervalMs: 500 }],
  ["preview-format-viewport", {
    chunks: [
      Array.from({ length: 48 }, (_, i) => `STEER-HISTORY-${String(i + 1).padStart(2, "0")} 正在执行的长回复。\n\n`).join(""),
      ...Array.from({ length: 150 }, () => "仍在执行。\n\n"),
    ],
    intervalMs: 1_200,
  }],
]);

export function mobileChatFixture(prompt) {
  if (prompt === "preview-format-stream-budget") return { chunks: streamingBudgetChunks(), intervalMs: 120 };
  if (prompt === "preview-format-stream-budget-fast") return { chunks: streamingBudgetChunks(15_000), intervalMs: 40 };
  const example = examples.get(prompt);
  if (!example) return undefined;
  if (example.chunks) return example;
  const points = [...example.text];
  const chunks = [];
  // Cut across words, whitespace, and Markdown delimiters on purpose.
  const sizes = [7, 1, 3, 11, 5, 2];
  for (let offset = 0, index = 0; offset < points.length; index++) {
    const width = sizes[index % sizes.length];
    chunks.push(points.slice(offset, offset + width).join(""));
    offset += width;
  }
  return { chunks, intervalMs: example.intervalMs };
}
