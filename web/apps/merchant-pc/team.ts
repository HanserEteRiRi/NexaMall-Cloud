export type Shop = {
  id: string, name: string, business: string, relationship: 'OWNER' | 'STAFF', actions: string[]
}
export type Role = {
  id: string, name: string, shop: string | null, template: boolean, version: number,
  enabled: boolean, actions: string[], scope: string
}
export const relevant = (role: Role, shop: Shop) => role.shop === null || role.shop === shop.id
