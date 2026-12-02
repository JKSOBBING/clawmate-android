// Older releases stored these labels in task traces and run records.
// Format system-generated text at display time so the original record stays intact.
export function phoneActivityText(value: string): string {
  return value.replace(/Mika · /gi, '手机任务 · ')
    .replace(/Mika 记忆 · [a-zA-Z0-9_]+/gi, '调用记忆工具')
    .replace(/ ?Mika\s+(手机任务|批量写入日程|系统操作|手机控制|虚拟屏)/gi, '$1')
    .replace(/Mika/gi, '手机助手');
}

// Older session indexes contain the preview alone, without a message kind.
export function phoneSessionPreview(value: string): string {
  return /^任务未完成[：:]无法启动或继续 Mika 手机任务$/.test(value) ? phoneActivityText(value) : value;
}
