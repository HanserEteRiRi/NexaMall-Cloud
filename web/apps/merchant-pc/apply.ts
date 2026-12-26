import type { BusinessApi } from '../../shared/business'
import { intent, read } from '../../shared/requests'

export type Submission = {
  id: string, version: number, status: 'APPROVED' | 'PENDING' | 'REJECTED',
  purpose: 'ONBOARD' | 'EXTEND', legalName: string, contact: string, reason?: string, submittedAt: string
}
export type Notice = {
  application: string, version: number, decision: 'APPROVED' | 'REJECTED', reason?: string, decidedAt: string
}
type Detail = { application: Submission, categories: string[], materials: string[] }
export type Proof = { id: string, content: string }
export type Draft = { legalName: string, contact: string, categories: string[], proof: string }

export async function dossier(api: BusinessApi, id: string) {
  const detail = await read<Detail>(api, '/applications/' + id)
  const proofs = await Promise.all(detail.materials.map(key => read<Proof>(api, '/materials/' + key)))
  return { ...detail, proofs }
}

export function problems(draft: Draft, available: string[], extend: boolean) {
  const valid = (s: string) => s.length > 0 && s.length <= 100 && s.trim() === s &&
    !/[\p{Cc}\p{Cs}]/u.test(s)
  const codes = draft.categories
  return {
    legalName: !extend && !valid(draft.legalName),
    contact: !valid(draft.contact),
    categories: !codes.length || codes.length > 3 || new Set(codes).size !== codes.length ||
      codes.some(code => !available.includes(code)),
    proof: !/^[a-zA-Z0-9 _-]{1,4086}$/.test(draft.proof) || !draft.proof.trim()
  }
}

// The two writes have independent receipts. Keep a successful proof across uncertain submissions.
export function applicationWriter(api: BusinessApi) {
  const upload = intent(api)
  const submit = intent(api)
  let saved: Proof | undefined
  function reset(previous?: Proof) {
    saved = previous
    upload.clear()
    submit.clear()
  }
  async function send(draft: Draft, extend: boolean, active: () => boolean) {
    const content = 'SYNTHETIC-' + draft.proof
    if (saved?.content !== content) {
      const result = await upload.send<{ id: string }>('/materials', { type: 'text/plain', content })
      saved = { id: result.id, content }
    }
    if (!active()) return
    await submit.send(extend ? '/extensions' : '/applications', {
      ...(extend ? {} : { legalName: draft.legalName }), contact: draft.contact,
      categories: [...draft.categories].sort(), materials: [saved.id]
    })
  }
  return { send, reset, edited: () => { submit.clear(); upload.clear() } }
}
