// This module has no transport, storage, account data or Android bridge.
import {generateChallenges} from './shared/challenge-browser.js'
import {analyzeSharedOutputs, supportsSharedDetector} from './shared/shared-detector'
import {decodeDetector} from './shared/detector-codec'
import {assertTokenizerBank,wrapProbe} from './shared/tokenizer-bank'
import {tokenizerPosterior,tokenizerVerdict,nextProbes,probingDone} from './shared/tokenizer-posterior'

let detector, bank, tokenizer, questions
if (!crypto.randomUUID) crypto.randomUUID = () => Array.from(crypto.getRandomValues(new Uint8Array(16)), x=>x.toString(16).padStart(2,'0')).join('')
export function initialize(data, bytes, tokens) {
  const candidate = decodeDetector(bytes)
  assertTokenizerBank(tokens)
  if (!supportsSharedDetector(data,candidate) || !data.models.length) throw Error('Incompatible bank')
  const names=data.models.map(m=>m.display_name || m.id)
  if(!names.every(n=>typeof n==='string' && n.length>0 && n.length<=256)) throw Error('Invalid bank')
  bank=data; detector=candidate; tokenizer=tokens
  return names
}
export function challenges() {
  questions=generateChallenges(3)
  return questions.map(q=>q.prompt)
}
export function detect(answers) {
  const outputs=Object.entries(answers).map(([i,text])=>({expected_count:questions[i].expected_count,text}))
  const a=analyzeSharedOutputs(outputs,bank,detector,{allowPartial:true})
  return {accepted:a.used_outputs, decision:a.decision, replay:a.evidence?.method==='exact-replay',
    ranking:a.results.map(r=>[r.display_name||r.model,r.probability])}
}
// Android sends one wrapped probe at a time, then feeds measured input usage back here.
export function probe(model, rows) {
  const base={id:null,prompt:wrapProbe(tokenizer,'')}
  if(!rows.length) return base
  const posterior=tokenizerPosterior(tokenizer,rows)
  if(rows.length>1 && rows[rows.length-1].probe===null) {
    if(rows[0].tokens!==rows[rows.length-1].tokens) return {result:'输入基线不稳定'}
    const v=tokenizerVerdict(tokenizer,posterior,model)
    const t=tokenizer.classes.find(c=>c.id===v.top.id)
    const label=v.kind==='unknown'?'未知分词器':(v.kind==='related'?'接近 ':'')+(t.series_zh||t.series||t.lab_name)
    return {result:label+(v.claim?.status==='inconsistent'?' · 与声明不符':'')}
  }
  if(!probingDone(posterior)) {
    const [id]=nextProbes(tokenizer,posterior,new Set(rows.map(r=>r.probe)),1)
    if(id) return {id,prompt:wrapProbe(tokenizer,tokenizer.probes.find(p=>p.id===id).text)}
  }
  return base
}
