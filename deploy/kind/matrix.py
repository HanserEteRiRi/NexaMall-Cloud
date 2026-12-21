"""Sequential cases. Only the resident workers drive recovery."""
import disruption
import interruption
import lab
import outage
import sampling
import settlement

SINGLE = (1, 2, 7, 3, 4)
MULTI = (5,)


def run(candidate, post, evidence):
    cases, start = (SINGLE, 5) if lab.single_node() else (MULTI, 2)
    total = start + len(cases) - 1
    for index, case in enumerate(cases, start):
        lab.preflight()
        print('Starting fault', case, 'order', index, flush=True)
        item = evidence[str(case)] = dict(start_ms=settlement.now(), monitor={})
        o = settlement.Order(index, total, post, candidate.command)
        with sampling.window(item['monitor'], post):
            if case in interruption.POINTS:
                detail = interruption.run(case, o)
            elif case == 3:
                data = outage.run(o, lambda value: candidate.deploy('payment', pause=value))
                fault = data.pop('outage')
                detail = dict(fault, order=data)
            else:
                detail = disruption.run(case, o)
            item.update(detail, end_ms=settlement.now())
        lab.require(item['monitor']['summary']['ok'] and all(
            peak['observed'] for peak in item['monitor']['queue_peaks'].values()), 'Blind monitoring window')
        for service in lab.SERVICES:
            candidate.audit(service)
        print('Verified case', case, detail['order']['totals'], flush=True)
