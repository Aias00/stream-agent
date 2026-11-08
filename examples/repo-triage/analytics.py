"""Read-only operational analysis owned by the repository business application."""
import collections
import time
import execution_report


def snapshot(db,repository=None,top=10):
    if type(top) is not int or not 1<=top<=50:raise ValueError('top must be 1..50')
    value=execution_report.report(db,repository)
    items=value.pop('items');published=[i for i in items if i.get('current_delivery',{} ) and i['current_delivery']['state']=='PUBLISHED']
    done=[i for i in items if i['latest_state']=='DONE']
    # A per-delivery number includes the lifetime cost of only those items with
    # a current-head receipt. It is not total fleet tokens divided by successes.
    delivered_known=sum(i['usage']['known_total_tokens'] for i in published)
    delivered_complete=bool(published) and all(i['usage']['complete'] for i in published)
    value.update(generated_at=time.time(),items_count=len(items),completed_items=len(done),
                 current_head_published_items=len(published),
                 current_head_delivery_actions=dict(collections.Counter(i['current_delivery']['action'] for i in published)),
                 latest_verdicts=dict(collections.Counter(i['latest_verdict'] or 'NO_RESULT' for i in items)),
                 delivery_cohort={'items':len(published),'known_total_tokens':delivered_known,'complete':delivered_complete,
                                  'mean_tokens_per_delivered_item':delivered_known/len(published) if delivered_complete else None},
                 rankings=sorted(items,key=lambda i:(-i['usage']['known_total_tokens'],i['repository'],i['number']))[:top],
                 repositories=sorted({r[0] for r in db.execute('SELECT DISTINCT repo FROM items')}))
    tables={r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    value['backpressure']=None
    if 'review_backpressure' in tables:
        row=db.execute('SELECT document FROM review_backpressure WHERE id=1').fetchone()
        if row:value['backpressure']=__import__('json').loads(row[0])
    value['failures']=[]
    if 'review_nodes' in tables:
        value['failures']=[dict(r) for r in db.execute("SELECT n.failure_code,COUNT(*) AS nodes FROM review_nodes n JOIN events e ON e.id=n.event_id WHERE n.failure_code IS NOT NULL"+(' AND e.repo=?' if repository else '')+' GROUP BY n.failure_code ORDER BY nodes DESC',(repository,) if repository else ())]
    value['limitations']+=['Failure codes describe the latest recorded node failure, not every historical failed attempt.','A current-head publication receipt is not proof that an approval was the right business decision.']
    return value
