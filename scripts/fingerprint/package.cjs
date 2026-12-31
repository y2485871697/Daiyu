const fs=require('node:fs'), zlib=require('node:zlib'), assert=require('node:assert/strict')
const load=name=>fs.readFileSync('data/'+name)
const {built_at,models}=JSON.parse(load('unified_bank.json'))
const bank={built_at,models:models.map(({id,display_name,family,family_name,response_count})=>({id,display_name,family,family_name,response_count}))}
const detector=load('shared_detector.bin'), tokenizer=JSON.parse(load('tokenizer_bank.json'))
const fp=require('./compiled.cjs')
const names=fp.initialize(bank,detector,tokenizer)
assert(names.length>1)
assert.throws(()=>fp.initialize({...bank,built_at:'mismatch'},detector,tokenizer))
assert.equal(new Set(fp.challenges()).size,3)
assert.equal(fp.detect({1:'12'}).ranking.length,0)
const samples=JSON.parse(load('unified_reference.jsonl').toString().split('\n',1)[0]).samples
const answers=samples.slice(0,3).map(r=>r.text)
const partial=fp.detect({2:answers[2]})
assert.equal(partial.accepted,1);assert.equal(partial.ranking[0][1],null)
const all=fp.detect(answers)
assert.equal(all.accepted,3);assert.equal(all.ranking.length,names.length)
const rows=[]
for(let i=0;i<23;i++) {
  const {id,prompt,result}=fp.probe('',rows)
  if(result){assert.ok(rows.length>=6);break}
  const j=tokenizer.probes.findIndex(p=>p.id===id)
  assert(prompt && i<22);rows.push({probe:id,tokens:50+(id===null?0:tokenizer.classes[0].counts[j])})
}
console.log({models:names.length,partial:partial.decision,triple:all.accepted,tokenizerSteps:rows.length})
fs.mkdirSync('out',{recursive:true})
for(const [file,data] of Object.entries({'bank.json':JSON.stringify(bank),'detector.bin':detector,'tokens.json':JSON.stringify(tokenizer)}))fs.writeFileSync('out/'+file+'.fpdata',zlib.gzipSync(data,{level:9}))
fs.copyFileSync('LICENSE','out/LICENSE.txt')
// Match the Android update manifest so unchanged upstream blobs stay offline.
const blobs=['unified_bank.json','shared_detector.bin','tokenizer_bank.json'].map(name=>{
  const bytes=load(name)
  return require('node:crypto').createHash('sha1').update(`blob ${bytes.length}\0`).update(bytes).digest('hex')
})
fs.writeFileSync('out/blobs.txt',blobs.join('\n')+'\n')
