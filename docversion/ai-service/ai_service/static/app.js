"use strict";
const text = document.querySelector("#text"), status = document.querySelector("#status"),
      submit = document.querySelector("#submit"), table = document.querySelector("#results");
const names = {SSN:"주민등록번호", CREDIT_CARD:"신용카드", BANK_ACCOUNT:"은행계좌", PHONE:"휴대전화", EMAIL:"이메일"};
text.addEventListener("input", () => document.querySelector("#count").textContent = `${Array.from(text.value).length.toLocaleString()}자`);
document.querySelector("#clear").addEventListener("click", () => { text.value=""; text.dispatchEvent(new Event("input")); table.hidden=true; table.tBodies[0].replaceChildren(); status.textContent="입력을 지웠습니다."; });
async function health() {
  try { const data=await (await fetch("/health", {cache:"no-store"})).json();
    document.querySelector("#health").textContent = {UP:"모델 준비 완료",STARTING:"모델을 불러오는 중입니다.",DOWN:"모델을 불러오지 못했습니다. 서비스 설정을 확인하세요."}[data.status] || "상태 확인 실패";
    document.querySelector("#metadata").textContent=JSON.stringify(data.model,null,2);
    if(data.status==="STARTING") setTimeout(health,2000);
  } catch (_) { document.querySelector("#health").textContent="서비스에 연결할 수 없습니다."; }
}
document.querySelector("#analyze-form").addEventListener("submit", async event => {
  event.preventDefault(); table.hidden=true; table.tBodies[0].replaceChildren();
  const original=text.value;
  if(Array.from(original).length>50000) { status.textContent="50,000자를 초과했습니다. 원문을 줄여 다시 검사하세요."; return; }
  submit.disabled=true; text.disabled=true; document.querySelector("#clear").disabled=true; status.textContent="AI 검사 중…";
  try {
    const bytes=new TextEncoder().encode(original), digest=await crypto.subtle.digest("SHA-256",bytes),
          sha=Array.from(new Uint8Array(digest),x=>x.toString(16).padStart(2,"0")).join(""), id=crypto.randomUUID();
    const response=await fetch("/v1/analyze",{method:"POST",headers:{"Content-Type":"application/json"},cache:"no-store",
      body:JSON.stringify({schemaVersion:"1",requestId:id,contentId:id,textSha256:sha,text:original,scope:"FULL"})});
    const data=await response.json();
    if(!response.ok || data.status!=="COMPLETED" || !data.coverage.complete) throw new Error(data.error?.code || "INCOMPLETE");
    for(const finding of data.findings) {
      const row=document.createElement("tr");
      for(const value of [names[finding.type] || finding.type,finding.start,finding.end,finding.confidence.toFixed(4)]) {
        const cell=document.createElement("td"); cell.textContent=String(value); row.appendChild(cell);
      } table.tBodies[0].appendChild(row);
    }
    table.hidden=data.findings.length===0;
    status.textContent=`검사 완료 · ${data.coverage.processedCharacters.toLocaleString()}자 · ${data.coverage.windows}개 창 · ${data.findings.length}개 탐지${data.findings.length===0?" (탐지 없음은 안전 보증이 아닙니다)":""}`;
    document.querySelector("#metadata").textContent=JSON.stringify(data.model,null,2);
  } catch(error) { status.textContent="검사 실패 · "+error.message; }
  finally { submit.disabled=false; text.disabled=false; document.querySelector("#clear").disabled=false; }
});
health();
