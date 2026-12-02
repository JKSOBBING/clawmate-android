// Format application-generated status labels from older records at display time.
// Evidence quotes and user-authored text retain their original wording.
export function phoneActivityText(value: string): string {
  if (value.indexOf('Mika') < 0 || /^\[E\d+\]/.test(value)) { return value; }
  return value.replace(/Mika · /g, '手机任务 · ')
    .replace(/Mika 记忆 · [a-zA-Z0-9_]+/g, '调用记忆工具')
    .replace(/ ?Mika\s+(手机任务|批量写入日程|系统操作|手机控制|虚拟屏|记忆|运行记录|采集)/g, '$1')
    .replace(/Mika (?=已停止|已读|无法继续|无法读取|未执行|未核实|未能登记|未返回|正在读取|没有读到|不再读取)/g, '手机助手')
    .replace(/(等待|交给|授权给|授权目录给|插话给|按需调用) Mika/g, '$1手机助手')
    .replace(/(条到本机)（Mika）/g, '$1');
}

// Older session indexes contain the preview alone, without a message kind.
export function phoneSessionPreview(value: string): string {
  return /^(任务未完成|任务完成|已取得部分结果|任务已停止)[：:]/.test(value) ? phoneActivityText(value) : value;
}
