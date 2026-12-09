export interface MailProvider { name: string; host: string; mode: string; hint: string; }
// Presets are configuration aids, not a claim that each service/account has passed acceptance.
export const MAIL_PROVIDERS: MailProvider[] = [
  { name: 'QQ / Foxmail邮箱', host: 'imap.qq.com', mode: 'password', hint: '在QQ邮箱网页开启IMAP并生成客户端授权码。Foxmail客户端中的其他邮箱应选择其实际服务商。' },
  { name: '网易163', host: 'imap.163.com', mode: 'password', hint: '在网页版开启IMAP并生成客户端授权码；已支持IMAP客户端ID声明。' },
  { name: '网易126', host: 'imap.126.com', mode: 'password', hint: '开启IMAP并使用客户端授权码；以账号设置显示的服务器为准。' },
  { name: '腾讯企业邮箱', host: 'imap.exmail.qq.com', mode: 'password', hint: '开启 IMAP 客户端服务后，填写完整的企业邮箱地址和客户端凭据。' },
  { name: '上海交大邮箱', host: 'mail.sjtu.edu.cn', mode: 'sjtu_imap', hint: '使用你的 jAccount 账号和密码登录。' },
  { name: '自定义 IMAP', host: '', mode: 'password', hint: '填写服务商提供的 IMAP TLS 服务器、端口和客户端凭据。' }
];
