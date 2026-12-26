import type { Locale } from '../../shared/language'

const zh = {
  ONBOARD: '入驻申请', EXTEND: '新增类目申请', PENDING: '审核中', APPROVED: '已通过', REJECTED: '已驳回',
  COMPUTER: '电脑', DIGITAL: '数码', FOOD: '食品',
  refresh: '刷新进度', loading: '正在读取申请…', submitting: '正在提交…', retry: '重试',
  reason: '驳回原因', revise: '请根据审核意见修改后重新提交。上一版将保留在申请记录中。',
  granted: '已授权类目', all: '所有可选类目均已授权。', open: '可在店铺页按已授权类目开店。',
  legal: '商户全称', contact: '联系信息', categories: '申请类目', proof: '合成材料',
  caution: '仅供演练。请使用虚构资料，切勿填写真实个人信息或商业数据。',
  invalid: '请输入 1 至 100 个字符，首尾不能有空格，也不能含控制字符。',
  select: '请选择 1 至 3 个未授权的类目。', proofHint: '填写虚构的凭证编号，例如 DOC-001。系统将自动添加前缀并上传为纯文本。',
  format: '请输入 1 至 4086 个英文字母、数字、空格、下划线或短横线，不能全为空格。',
  submit: '提交审核', resubmit: '修改并重交', pending: '已提交，请等待审核。结果将显示在审核通知中。',
  history: '申请记录', inbox: '审核通知', empty: '暂无申请记录', quiet: '暂无审核通知',
  back: '返回当前申请', previous: '上一页', next: '下一页', date: '提交时间',
  check: '请先刷新核对最新进度。若未提交，可用原内容重试。', sending: '提交已受理，请刷新核对进度。',
  one: '本次只提交下方一份材料。全部原材料可在申请记录中查看。'
}
const ja: typeof zh = {
  ONBOARD: '出店申請', EXTEND: '取扱カテゴリの追加申請', PENDING: '審査中', APPROVED: '承認済み', REJECTED: '差し戻し',
  COMPUTER: 'パソコン', DIGITAL: 'デジタル機器', FOOD: '食品',
  refresh: '最新の状況を確認', loading: '申請を読み込んでいます…', submitting: '送信中…', retry: '再試行',
  reason: '差し戻しの理由', revise: '審査結果を確認し、修正して再申請してください。前の版は申請履歴に残ります。',
  granted: '承認済みカテゴリ', all: 'すべてのカテゴリが承認済みです。', open: '店舗ページで承認済みのカテゴリを選んで出店できます。',
  legal: '事業者名', contact: '連絡先', categories: '申請するカテゴリ', proof: 'テスト用資料',
  caution: '練習用です。架空の情報のみを使用し、実際の個人情報や事業情報を入力しないでください。',
  invalid: '1～100 文字で入力してください。前後の空白や制御文字は使えません。',
  select: '未承認のカテゴリを 1～3 件選択してください。', proofHint: '架空の資料番号を入力してください（例 DOC-001）。接頭辞を付けてプレーンテキストで送信します。',
  format: '半角英数字、空白、アンダースコア、ハイフンの 1～4086 文字で入力してください。空白だけでは登録できません。',
  submit: '審査を申請', resubmit: '修正して再申請', pending: '審査結果をお待ちください。結果は審査通知に届きます。',
  history: '申請履歴', inbox: '審査通知', empty: '申請履歴はありません', quiet: '審査通知はありません',
  back: '現在の申請に戻る', previous: '前のページ', next: '次のページ', date: '申請日時',
  check: '最新の状況をご確認ください。未送信の場合は同じ内容で再試行できます。', sending: '申請を受け付けました。最新の状況をご確認ください。',
  one: '今回は下記の資料 1 件のみを送信します。過去の資料は申請履歴で確認できます。'
}
const en: typeof zh = {
  ONBOARD: 'Merchant application', EXTEND: 'Apply for more categories', PENDING: 'In review', APPROVED: 'Approved', REJECTED: 'Rejected',
  COMPUTER: 'Computers', DIGITAL: 'Electronics', FOOD: 'Food',
  refresh: 'Check progress', loading: 'Loading applications…', submitting: 'Submitting…', retry: 'Retry',
  reason: 'Reason for rejection', revise: 'Review the feedback and resubmit. The previous version stays in your history.',
  granted: 'Approved categories', all: 'All available categories are approved.', open: 'Open a shop in any approved category from the shops page.',
  legal: 'Legal business name', contact: 'Contact details', categories: 'Requested categories', proof: 'Sample document',
  caution: 'Practice only. Use fictional details. Keep real personal and business data out of this form.',
  invalid: 'Enter 1–100 characters without surrounding spaces or control characters.',
  select: 'Select 1–3 categories you do not already have.', proofHint: 'Enter a fictional reference such as DOC-001. We add the prefix and upload it as plain text.',
  format: 'Use 1–4086 English letters, numbers, spaces, underscores or hyphens. Include at least one non-space character.',
  submit: 'Submit for review', resubmit: 'Resubmit changes', pending: 'Your application is under review. Check review notices for the result.',
  history: 'Application history', inbox: 'Review notices', empty: 'No applications yet', quiet: 'No review notices yet',
  back: 'Back to current application', previous: 'Previous page', next: 'Next page', date: 'Submitted',
  check: 'Check progress before retrying. If no submission appears, retry with the same details.', sending: 'Submission received. Refresh to check progress.',
  one: 'Only the document below will be submitted. All earlier documents remain available in your history.'
}
export const applyCopy: Record<Locale, typeof zh> = { 'zh-CN': zh, ja, en }
