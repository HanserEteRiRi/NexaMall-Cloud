import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { intent, read, statusOf } from '../../shared/requests'
import { copy } from './copy'

export function useCopy() {
  const { locale } = useI18n()
  return computed(() => copy[locale.value as Locale])
}

export type Submission = {
  id: string, applicant: string, legalName: string, contact: string, version: number,
  purpose: 'ONBOARD' | 'EXTEND', status: 'PENDING' | 'REJECTED' | 'APPROVED',
  reason?: string, submittedAt: string
}
type Detail = { application: Submission, categories: string[], materials: string[] }
type Proof = { id: string, content: string }

export async function dossier(api: BusinessApi, item: Pick<Submission, 'id' | 'applicant' | 'version'>) {
  const result = await read<Detail>(api, '/applications/' + item.id)
  const { application, materials } = result
  if (application.id !== item.id || application.applicant !== item.applicant ||
      application.version !== item.version) throw new Error('Unexpected submission')
  const proofs = await Promise.all(materials.map(async id => {
    const proof = await read<Proof>(api, '/materials/' + id)
    if (proof.id !== id) throw new Error('Unexpected document')
    return proof
  }))
  return { ...result, proofs }
}

export type Business = { application: string, version: number, business: string, legalName: string, applicant: string }
export type Shop = { id: string, business: string, name: string, restrictionReason?: string, version: number }
export type Policy = {
  version: number, intent: 'OPEN' | 'PAUSED', restriction: 'NONE' | 'BUSINESS' | 'RISK',
  closed: boolean, reason: 'CLOSED' | 'OPEN' | 'PAUSED' | 'BUSINESS' | 'RISK',
  publish: boolean, newOrders: boolean, pay: boolean, ship: boolean, refundUnshipped: boolean,
  history: boolean, support: boolean, refund: boolean
}
export type Action = 'FREEZE_BUSINESS' | 'FREEZE_RISK' | 'UNFREEZE'

export function actions(policy: Policy): Action[] {
  const choices: Action[] = []
  if (!policy.closed) {
    if (policy.restriction !== 'BUSINESS') choices.push('FREEZE_BUSINESS')
    if (policy.restriction !== 'RISK') choices.push('FREEZE_RISK')
    if (policy.restriction !== 'NONE') choices.push('UNFREEZE')
  }
  return choices
}

export function validReason(text: string, optional = false) {
  return (optional && text === '') || (text.length > 0 && text.length <= 200 &&
    text.trim() === text && !/[\p{Cc}\p{Cs}]/u.test(text))
}

// A receipt may reflect a previous attempt. Always fetch the actual version after
// either a receipt or a conflict. Never turn an uncertain response into a new write.
export function command(api: BusinessApi) {
  const writer = intent(api)
  async function execute(path: string, body: object, refresh: () => Promise<void>) {
    let conflict = false
    try { await writer.send(path, body) }
    catch (error) {
      if (statusOf(error) !== 409) throw error
      conflict = true
      writer.clear()
    }
    await refresh()
    return conflict
  }
  return { execute, clear: writer.clear }
}
