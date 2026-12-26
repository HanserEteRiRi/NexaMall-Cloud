export type Area = 'buyer' | 'merchant' | 'platform'
export type Pc = Readonly<{
  area: Area
  client: `${Area}-pc`
  origin: string
  audience: `${Area}-api`
  scope: string
}>
