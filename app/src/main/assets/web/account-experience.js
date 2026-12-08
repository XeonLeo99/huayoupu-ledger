/* Account presentation. Native storage owns every balance, preference and transfer. */
const AccountExperience=(()=>{
 let detail=null;
 const icon=(name)=>`<i class="fa-solid fa-${name}" aria-hidden="true"></i>`;
 const parse=value=>{const result=JSON.parse(value);if(!result.ok)throw Error(result.error||'操作失败，请重试');return result};
 const find=uid=>accounts.find(a=>a.uid===uid);
 const symbol=a=>`<span class="account-app-symbol">${accountSymbol(a?.kind||'custom')}</span>`;
 const fmt=cents=>assetsHidden?'****':cents<0?signedMoney(Math.abs(cents)):'¥ '+money(cents);
 const fmtDelta=cents=>assetsHidden?'****':`${cents>=0?'+':'−'} ¥ ${money(Math.abs(cents))}`;
 const localDateStr=(t=Date.now())=>localTime(t).slice(0,10);
 const kindSubtitle=a=>{
  const roles=accountDefaultRoles(a);
  if(roles.length)return roles.join(' · ');
  if(a.type==='LIABILITY')return '信用账户 · 负债';
  if(a.kind==='invest'){
   const profit=Number(a.totalProfitCents||0);
   return a.includedInAssets===false?'理财账户 · 不计入总资产':(profit?'理财账户 · 累计收益 '+fmtDelta(profit):'理财账户');
  }
  if(a.kind==='fund')return a.includedInAssets===false?'公积金专户 · 不计入总资产':'公积金专户';
  return a.includedInAssets===false?'不计入总资产':'';
 };
 const preferred=a=>!!(a.isDefault||a.isWechatDefault||a.isAlipayDefault);
 const orderedAccounts=()=>[...accounts].sort((a,b)=>Number(preferred(b))-Number(preferred(a)));

 function ensureRecurringEntry(){
  let card=$('recurring-entry');
  if(!card){
   card=document.createElement('button');card.type='button';card.id='recurring-entry';card.className='recurring-entry-card';
   $('account-preferences').after(card);
   card.onclick=()=>manageRecurring();
  }
  const active=(recurringPlans||[]).filter(p=>p.enabled);
  const next=active.filter(p=>!p.matchByNotification).map(p=>p.nextRunDate).sort()[0];
  card.innerHTML=`<span class="recurring-entry-icon">${icon('calendar-check')}</span><span class="recurring-entry-copy"><b>定投 / 周期扣款</b><small>${active.length?`${active.length} 个计划运行中${next?` · 下次 ${next}`:' · 按实扣通知匹配'}`:'设置每月定投转入或浮动限额实扣，自动更新余额且不误计消费'}</small></span>${icon('chevron-right')}`;
 }
 function ensurePendingValuations(){
  const list=pendingValuations||[];
  let box=$('pending-valuations-card');
  if(!list.length){if(box)box.remove();return}
  const targets=accounts.filter(a=>a.kind==='invest'||a.kind==='fund').concat(accounts.filter(a=>a.type==='ASSET'&&a.kind!=='invest'&&a.kind!=='fund'));
  if(!targets.length){if(box)box.remove();return}
  if(!box){
   box=document.createElement('section');box.id='pending-valuations-card';box.className='pending-valuations-card';
   ($('recurring-entry')||$('account-preferences')).after(box);
  }
  box.innerHTML=`<div class="pending-val-head"><b>待确认理财收益（${list.length}）</b><small>来自通知播报，确认后入账账户</small></div>`+list.map(v=>`<div class="pending-val-row" data-pending-uid="${escapeText(v.uid)}"><div class="pending-val-info"><b>${escapeText(v.providerLabel)} · ${escapeText(localDateStr(v.occurredAt))}</b><strong class="${v.deltaCents>=0?'income':'loss'}">${fmtDelta(v.deltaCents)}</strong><small>${escapeText(v.summary)}</small></div><div class="pending-val-controls"><select aria-label="选择理财账户" data-pending-acc="${escapeText(v.uid)}">${targets.map(a=>`<option value="${escapeText(a.uid)}">${escapeText(a.name)}</option>`).join('')}</select><button type="button" class="primary" data-pending-confirm="${escapeText(v.uid)}">记入</button><button type="button" data-pending-dismiss="${escapeText(v.uid)}">忽略</button></div></div>`).join('');
  box.querySelectorAll('[data-pending-confirm]').forEach(b=>b.onclick=()=>{
   const uid=b.dataset.pendingConfirm,sel=box.querySelector(`[data-pending-acc="${uid}"]`);
   try{if(!native?.confirmPendingValuation)throw Error('请在 Android 应用中确认');parse(native.confirmPendingValuation(uid,sel.value));refresh();assets();notify('收益已记入账户')}catch(e){notify(e.message)}
  });
  box.querySelectorAll('[data-pending-dismiss]').forEach(b=>b.onclick=()=>{
   try{if(!native?.dismissPendingValuation)throw Error('请在 Android 应用中操作');parse(native.dismissPendingValuation(b.dataset.pendingDismiss));refresh();assets()}catch(e){notify(e.message)}
  });
 }

 function assets(){
  const included=accounts.filter(a=>a.includedInAssets!==false),total=type=>included.filter(a=>a.type===type).reduce((s,a)=>s+a.amountCents,0);
  $('net-amount').innerHTML=assetsHidden?'****':`${total('ASSET')<total('LIABILITY')?'− ':''}<small>¥</small>${money(Math.abs(total('ASSET')-total('LIABILITY')))}`;
  $('asset-summary').innerHTML=`<div>总资产<b>${fmt(total('ASSET'))}</b></div><div>总负债<b>${fmt(total('LIABILITY'))}</b></div>`;
  $('account-count').textContent=`共 ${accounts.length} 个账户`;
  $('account-preferences').innerHTML='<h2 class="sr-only" id="account-preferences-title">默认记账扣款偏好</h2><div class="preference-controls" role="group" aria-labelledby="account-preferences-title">'+[['common','通用','wallet','isDefault'],['wechat','微信','','isWechatDefault'],['alipay','支付宝','','isAlipayDefault']].map(([channel,label,glyph,flag])=>{
   const account=accounts.find(a=>a[flag]);return `<button type="button" data-preference="${channel}" aria-label="${label}默认扣款，当前${escapeText(account?.name||(channel==='common'?'未设置':'跟随通用'))}，点击设置"><span class="preference-surface">${channel==='common'?icon(glyph):symbol({kind:channel})}<span>默认扣款</span>${icon('chevron-down')}</span></button>`;
  }).join('')+'</div>';
  $('account-preferences').querySelectorAll('[data-preference]').forEach(b=>b.onclick=()=>choosePreference(b.dataset.preference));
  ensureRecurringEntry();
  ensurePendingValuations();
  $('accounts').innerHTML=orderedAccounts().map(a=>{const sub=kindSubtitle(a);return `<button type="button" class="reference-account-row" data-account="${a.id}" aria-label="查看账户 ${escapeText(a.name)}">${symbol(a)}<span class="account-identity"><b>${escapeText(a.name)}</b>${sub?`<small>${escapeText(sub)}</small>`:''}</span><strong>${fmt(a.amountCents)}</strong>${icon('chevron-right')}</button>`}).join('')||'<div class="empty-state">还没有账户<br>添加常用账户，让收支各有所属</div>';
  $('accounts').querySelectorAll('[data-account]').forEach(b=>b.onclick=()=>open(Number(b.dataset.account)));
  $('hide-assets').setAttribute('aria-label',assetsHidden?'显示资产':'隐藏资产');$('hide-assets').setAttribute('aria-pressed',String(assetsHidden));$('hide-assets').innerHTML=icon(assetsHidden?'eye-slash':'eye');
  if(detail&&page==='account-detail')renderDetail(false);
 }
 function choose(title,current,onChoose,allowNone=true,noneLabel='不关联账户'){
  showSheet(title,`${allowNone?`<button class="account-choice" data-account-uid="">${icon('ban')}<span>${noneLabel}</span>${!current?icon('check'):''}</button>`:''}<div class="account-picker">${orderedAccounts().map(a=>`<button class="account-choice ${a.uid===current?'selected':''}" data-account-uid="${a.uid}" aria-label="${escapeText(a.name)}，余额${money(a.amountCents)}">${symbol(a)}<span><b>${escapeText(a.name)}</b><small>${fmt(a.amountCents)}</small></span>${a.uid===current?icon('check'):''}</button>`).join('')||'<p class="sheet-copy">请先在资产页添加账户。</p>'}</div>`);
  $('sheet').classList.add('account-picker-sheet');
  UiScroll.mount(document.querySelector('.account-picker'),5);
  $('sheet-content').querySelectorAll('[data-account-uid]').forEach(b=>b.onclick=()=>{try{onChoose(b.dataset.accountUid||null);closeSheet();}catch(error){notify(error.message)}});
 }
 function choosePreference(channel){
  const key={common:'isDefault',wechat:'isWechatDefault',alipay:'isAlipayDefault'}[channel];
  choose(`${{common:'通用',wechat:'微信',alipay:'支付宝'}[channel]}默认账户`,accounts.find(a=>a[key])?.uid,uid=>{
   if(!native)throw Error('请在 Android 应用中设置账户');parse(native.setAccountPreference(channel,uid||''));refresh();assets();
  },channel!=='common','跟随通用默认');
 }
 function edit(id=0){
  const a=accounts.find(a=>a.id===id)||{id:0,name:'',description:'',amountCents:0,type:'ASSET',kind:'alipay',includedInAssets:true};
  const nameLimit=20;
  const bank=!!accountBank(a.kind)||a.kind==='bank';
  const initialKind=bank?'bank':a.kind;
  showSheet(id?'编辑账户':'添加新账户',`<form id="account-form" class="reference-account-form" novalidate>
   <div class="account-type-grid" role="group" aria-label="常用账户类别">${[['wechat','微信'],['alipay','支付宝'],['bank','银行卡'],['cash','现金']].map(([kind,label])=>`<button type="button" data-account-kind="${kind}" class="${initialKind===kind?'selected':''}">${symbol({kind})}<span>${label}</span></button>`).join('')}</div>
   <div class="account-extra-kinds" role="group" aria-label="专项资产账户">${[['invest','理财账户'],['fund','公积金'],['custom','其他账户']].map(([kind,label])=>`<button type="button" data-extra-kind="${kind}" class="${initialKind===kind?'selected':''}">${symbol({kind})}<span>${label}</span></button>`).join('')}</div>
   <input id="account-kind" type="hidden" value="${escapeText(initialKind)}"/>
   <div id="account-bank-field" class="account-bank-fields" ${bank?'':'hidden'}><label>选择银行<select id="account-bank">${bankOptions.map(b=>`<option value="${escapeText(b.kind)}">${escapeText(b.label)}</option>`).join('')}<option value="bank">其他银行</option></select></label><label>银行卡类型<select id="account-type"><option value="ASSET">储蓄卡</option><option value="LIABILITY">信用卡</option></select></label></div>
   <label class="account-name-field" for="account-name"><span>账户名称（如：招商银行储蓄卡、基金理财）</span><input id="account-name" maxlength="40" value="${escapeText(a.name||(id?'':'支付宝'))}" placeholder="账户名称" aria-describedby="account-name-count account-name-error"/><span id="account-name-count" class="account-name-count" aria-live="polite"></span></label>
   <p id="account-name-error" role="alert" class="account-field-error" hidden></p>
   <label class="account-balance-field" for="account-amount"><span>¥</span><input id="account-amount" aria-label="当前账户余额" inputmode="decimal" type="text" maxlength="15" value="${id?a.amountCents/100:'0'}" placeholder="0" aria-describedby="account-amount-error"/></label>
   <p id="account-amount-error" role="alert" class="account-field-error" hidden></p>
   <details class="account-advanced"><summary>高级选项（计入资产、备注） ${icon('chevron-down')}</summary><label class="account-include"><span>计入总资产</span><input id="account-included" type="checkbox" ${a.includedInAssets!==false?'checked':''}/></label><label for="account-description">备注<input id="account-description" maxlength="80" value="${escapeText(a.description)}" placeholder="可选"/></label>${!bank&&a.type==='LIABILITY'?'<p class="sheet-copy">此账户保留负债类型。</p>':''}</details>
   <button class="reference-primary" id="save-account" type="submit">${id?'保存账户':'保存并创建账户'}</button>
  </form>`);
  $('sheet').classList.add('account-editor-sheet');$('account-bank').value=bank?a.kind:(bankOptions[0]?.kind||'bank');$('account-type').value=a.type;
  const kindLabel=kind=>kind==='bank'?(accountBank($('account-bank').value)?.label||'银行卡'):({wechat:'微信',alipay:'支付宝',cash:'现金',invest:'理财账户',fund:'公积金',custom:'其他账户'}[kind]||'其他账户');
  let lastName=kindLabel(initialKind);
  function updateKind(){
   const kind=$('account-kind').value;$('account-bank-field').hidden=kind!=='bank';
   $('sheet-content').querySelectorAll('[data-account-kind]').forEach(e=>e.classList.toggle('selected',e.dataset.accountKind===kind));
   $('sheet-content').querySelectorAll('[data-extra-kind]').forEach(e=>e.classList.toggle('selected',e.dataset.extraKind===kind));
   const name=kindLabel(kind);
   if(!$('account-name').value.trim()||$('account-name').value===lastName)$('account-name').value=name;lastName=name;updateNameCount();
  }
  $('account-kind').onchange=updateKind;$('account-bank').onchange=updateKind;
  $('sheet-content').querySelectorAll('[data-account-kind]').forEach(b=>b.onclick=()=>{$('account-kind').value=b.dataset.accountKind;updateKind()});
  $('sheet-content').querySelectorAll('[data-extra-kind]').forEach(b=>b.onclick=()=>{$('account-kind').value=b.dataset.extraKind;updateKind()});
  const validate=()=>{const v=$('account-amount').value.trim(),error=!v?'请输入余额，可填 0':!/^-?\d+(\.\d{1,2})?$/.test(v)?'请输入有效余额，最多两位小数':Math.abs(Number(v))>999999999.99?'账户余额过大':'';$('account-amount-error').textContent=error;$('account-amount-error').hidden=!error;$('account-amount').setAttribute('aria-invalid',String(!!error));return !error};
  const nameError=message=>{const input=$('account-name');$('account-name-error').textContent=message;$('account-name-error').hidden=!message;input.setAttribute('aria-invalid',String(!!message));return !message};
  const nameTooLong=()=>Array.from($('account-name').value.trim()).length>nameLimit && !(id&&$('account-name').value===a.name);
  function updateNameCount(){const value=$('account-name').value.trim(),count=Array.from(value).length;$('account-name-count').textContent=`${count}/${nameLimit}${count>nameLimit&&!nameTooLong()?' · 原名称可保留':''}`;$('account-name-count').classList.toggle('over-limit',nameTooLong())}
  const validateName=()=>nameError(!$('account-name').value.trim()?'请输入账户名称':nameTooLong()?'账户名称最多 20 个字符':'');
  $('account-name').onblur=validateName;$('account-name').oninput=()=>{updateNameCount();if(nameTooLong()||$('account-name').getAttribute('aria-invalid')==='true')validateName()};updateNameCount();
  $('account-amount').onblur=validate;
  $('account-form').onsubmit=e=>{e.preventDefault();if(!validateName()){$('account-name').focus();return}if(!validate()){$('account-amount').focus();return}try{
   const kind=$('account-kind').value;parse(native.saveAccount(JSON.stringify({id:a.id,name:$('account-name').value,kind:kind==='bank'?$('account-bank').value:kind,type:kind==='bank'?$('account-type').value:id?a.type:'ASSET',amount:$('account-amount').value,description:$('account-description').value,includedInAssets:$('account-included').checked})));
   closeSheet();refresh();assets();if(id&&detail)renderDetail();notify('账户已保存');
  }catch(error){if(['账户名称已存在，请使用其他名称','账户名称最多 20 个字符'].includes(error.message)){nameError(error.message);$('account-name').focus()}else notify(error.message||'保存失败，内容已保留')}};
 }
 function open(id){
  const a=accounts.find(a=>a.id===id);if(!a){notify('账户已不存在');return}
  detail={uid:a.uid,month:localMonth(Date.now()),filter:'all',offset:0,rows:[]};go('account-detail');renderDetail();remember();
 }
 function renderDetail(reload=true,append=false){
  if(!detail)return;const a=find(detail.uid);if(!a){detail=null;go('assets');return}
  if(reload){if(!append)detail.offset=0;try{const result=parse(native.accountDetails(a.uid,detail.month,detail.filter,detail.offset));detail.rows=append?[...detail.rows,...result.rows]:result.rows;detail.hasMore=result.hasMore;detail.nextOffset=result.nextOffset;detail.expense=result.expenseCents;detail.income=result.incomeCents;detail.error='';if(a.kind==='invest'&&native?.accountValuations){const val=parse(native.accountValuations(a.uid,detail.month,0));detail.valuations=val.rows||[];detail.valSummary=val.summary||null}else{detail.valuations=[];detail.valSummary=null}}catch(error){detail.error=error.message}}
  const isInvest=a.kind==='invest',valSummary=detail.valSummary;
  const valMarkup=isInvest?`<section class="invest-summary-card"><div class="invest-metrics"><div><span>投入本金</span><b>${fmt(valSummary?valSummary.netInvestedCents:(a.netInvestedCents||0))}</b></div><div><span>累计盈亏</span><b class="${(valSummary?valSummary.totalProfitCents:(a.totalProfitCents||0))>=0?'income':'loss'}">${fmtDelta(valSummary?valSummary.totalProfitCents:(a.totalProfitCents||0))}</b></div><div><span>今日盈亏</span><b class="${(valSummary?.todayProfitCents||0)>=0?'income':'loss'}">${fmtDelta(valSummary?.todayProfitCents||0)}</b></div></div>${(detail.valuations||[]).length?`<div class="invest-valuation-list"><h3>本月每日盈亏</h3>${detail.valuations.map(v=>`<button type="button" class="valuation-row" data-valuation-uid="${escapeText(v.uid)}"><span><b>${escapeText(v.date)}</b><small>${escapeText(v.note||'市值更新')} · 市值 ${fmt(v.balanceAfterCents)}</small></span><strong class="${v.deltaCents>=0?'income':'loss'}">${fmtDelta(v.deltaCents)}</strong></button>`).join('')}</div>`:'<p class="invest-empty-hint">点右上角「记今日盈亏」记录每天收益波动，不计入日常消费与预算</p>'}</section>`:'';
  $('account-detail').innerHTML=`<header class="account-detail-header"><button aria-label="返回我的资产" id="account-back">${icon('chevron-left')}<span>我的资产</span></button><h1>${escapeText(a.name)}</h1><button aria-label="账户操作" id="account-overflow">${icon('ellipsis')}</button></header>
   <section class="account-detail-balance"><div class="account-detail-identity">${symbol(a)}<span class="account-detail-name"><b>${escapeText(a.name)}</b><span class="account-detail-tags">${[accountBank(a.kind)||a.kind==='bank'?(a.type==='LIABILITY'?'信用卡':'储蓄卡'):({wechat:'微信账户',alipay:'支付宝账户',cash:'现金账户',invest:'理财账户',fund:'公积金专户'}[a.kind]||(a.type==='LIABILITY'?'负债账户':'资产账户')),...accountDefaultRoles(a),...(a.includedInAssets===false?['不计入总资产']:[])].map(label=>`<span>${escapeText(label)}</span>`).join('')}</span></span></div><div class="account-detail-actions"><button id="account-add-bill" class="reference-primary">${isInvest?'转入/转出':'+ 记一笔'}</button><button id="account-calibrate">${isInvest?'记今日盈亏':'校准余额'}</button></div><div class="account-balance-line"><div><strong>${fmt(a.amountCents)}</strong><p>${a.type==='LIABILITY'?'当前账户待还金额':isInvest?'当前账户总市值':'当前账户可用余额'}</p></div></div><div class="account-month-totals"><div>本月支出<b>¥ ${money(detail.expense)}</b></div><div>本月收入<b>¥ ${money(detail.income)}</b></div></div></section>
   ${valMarkup}
   <div class="account-detail-toolbar"><button id="account-month">${detail.month.replace('-','年')}月 ${icon('chevron-down')}</button><div role="group" aria-label="账户明细筛选">${[['all','全部'],['expense','支出'],['income','收入'],['transfer','转账']].map(([value,label])=>`<button data-account-filter="${value}" class="${detail.filter===value?'active':''}" aria-pressed="${detail.filter===value}">${label}</button>`).join('')}</div></div>
   <div id="account-detail-rows">${detail.error?`<p class="empty-state" role="alert">${escapeText(detail.error)}<button id="account-retry">重新加载</button></p>`:detailRows()}</div>${detail.hasMore?'<button class="load-more-records" id="account-more">加载更多</button>':''}
   <footer class="account-detail-footer"><button class="reference-primary" id="account-add-expense">${icon(isInvest?'chart-line':'pen')} ${isInvest?'更新今日盈亏 / 市值':'为此账户记一笔支出'}</button></footer>`;
  $('account-back').onclick=()=>go('assets');$('account-overflow').onclick=overflow;
  $('account-calibrate').onclick=()=>isInvest?recordValuation(a):edit(a.id);
  $('account-add-bill').onclick=()=>isInvest?transfer():(()=>{beginManual();RecordExperience.setManualAccount(a.uid);})();
  $('account-add-expense').onclick=()=>isInvest?recordValuation(a):(()=>{beginManual();RecordExperience.setManualAccount(a.uid);})();
  $('account-detail').querySelectorAll('[data-valuation-uid]').forEach(b=>b.onclick=()=>{const uid=b.dataset.valuationUid;showSheet('撤销这条盈亏记录？','<p class="sheet-copy">删除后将自动回滚该笔盈亏对账户市值的调整。</p><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="danger" id="val-delete-confirm">确认删除</button></div>');$('val-delete-confirm').onclick=()=>{try{parse(native.deleteValuation(uid));closeSheet();refresh();renderDetail();notify('已删除盈亏记录')}catch(e){notify(e.message)}}});
  $('account-month').onclick=()=>{showSheet('选择账户月份',`<input id="account-month-picker" class="month-input" type="month" min="2000-01" max="2100-12" value="${detail.month}"/><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button id="account-month-apply" class="primary">确定</button></div>`);$('sheet').classList.add('native-picker-sheet');$('account-month-apply').onclick=()=>{const v=$('account-month-picker').value;if(!$('account-month-picker').checkValidity()||!v)return;detail.month=v;detail.offset=0;renderDetail();closeSheet();remember()}};
  $('account-detail').querySelectorAll('[data-account-filter]').forEach(b=>b.onclick=()=>{detail.filter=b.dataset.accountFilter;detail.offset=0;renderDetail();remember()});
  $('account-detail').querySelectorAll('[data-account-record]').forEach(b=>b.onclick=()=>openRecord(Number(b.dataset.accountRecord)));
  $('account-detail').querySelectorAll('[data-transfer-uid]').forEach(b=>b.onclick=()=>transfer(b.dataset.transferUid));
  if($('account-more'))$('account-more').onclick=()=>{detail.offset=detail.nextOffset;renderDetail(true,true);remember()};if($('account-retry'))$('account-retry').onclick=()=>renderDetail();
 }
 function detailRows(){let day='';return detail.rows.map(r=>{const date=localTime(r.occurredAt),key=date.slice(0,10),heading=key===day?'':`<h2 class="account-day">${key.replace(/-/g,'/')}</h2>`;day=key;const transfer=r.kind==='transfer',income=transfer?r.direction==='IN':r.direction==='INCOME',name=transfer?(income?'从 '+r.fromName+' 转入':'转至 '+r.toName):r.merchant;return heading+`<button class="account-detail-row" ${transfer?`data-transfer-uid="${r.uid}"`:`data-account-record="${r.id}"`}>${transfer?`<span class="category-icon">${icon('right-left')}</span>`:ledgerIcon(r)}<span><b>${escapeText(name)}</b><small>${date.slice(11)} · ${escapeText(r.category)}${r.requiresReimbursement?' · 待报销':''}</small></span><strong class="${income?'income':''}">${signedMoney(r.amountCents,income)}</strong></button>`}).join('')||'<div class="empty-state">这个月还没有相关明细</div>'}
 function overflow(){const a=find(detail.uid);showSheet('账户操作',`<button class="sheet-row" id="account-edit-action">编辑账户 ${icon('pen')}</button><button class="sheet-row" id="account-transfer-action">账户间转账 ${icon('right-left')}</button><button class="sheet-row danger" id="account-delete-action">删除账户 ${icon('trash-can')}</button>`);$('account-edit-action').onclick=()=>edit(a.id);$('account-transfer-action').onclick=()=>transfer();$('account-delete-action').onclick=()=>{showSheet('删除这个账户？','<p class="sheet-copy">已有账单会保留；存在转账记录时，请先处理相关转账。</p><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="primary" id="account-delete-confirm">删除账户</button></div>');$('account-delete-confirm').onclick=()=>{try{parse(native.deleteAccount(a.id));detail=null;closeSheet();refresh();go('assets');notify('账户已删除')}catch(e){notify(e.message)}}}}
 function transfer(uid=''){
  const bytes=new Uint8Array(16);crypto.getRandomValues(bytes);bytes[6]=(bytes[6]&15)|64;bytes[8]=(bytes[8]&63)|128;
  const hex=[...bytes].map(n=>n.toString(16).padStart(2,'0')).join(''),commandUid=uid||`${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
  let saving=false;
  let value=null;try{if(uid)value=parse(native.transferDetails(uid)).transfer}catch(e){notify(e.message);return}
  const options=selected=>accounts.map(a=>`<option value="${a.uid}" ${a.uid===selected?'selected':''}>${escapeText(a.name)}</option>`).join('');
  const from=value?.fromUid||detail?.uid||accounts[0]?.uid,to=value?.toUid||accounts.find(a=>a.uid!==from)?.uid;
  showSheet(uid?'转账详情':'账户间转账',`<form id="transfer-form" class="transfer-form"><p class="sheet-copy">同步更新两个账户余额，不计入收入和支出。</p><label>转出账户<select id="transfer-from">${options(from)}</select></label><label>转入账户<select id="transfer-to">${options(to)}</select></label><label>转账金额<input id="transfer-amount" inputmode="decimal" value="${value?value.amountCents/100:''}" placeholder="0" required/></label><label>交易时间<input type="datetime-local" id="transfer-time" value="${localTime(value?.occurredAt||Date.now())}" required/></label><label>备注<input id="transfer-note" maxlength="500" value="${escapeText(value?.note||'')}"/></label><p id="transfer-error" role="alert" hidden></p><div class="sheet-actions">${uid?'<button type="button" id="transfer-delete">删除转账</button>':'<button type="button" onclick="closeSheet()">取消</button>'}<button class="primary" type="submit">保存转账</button></div></form>`);
  $('transfer-form').onsubmit=e=>{e.preventDefault();if(saving)return;saving=true;try{parse(native.saveTransfer(JSON.stringify({uid:commandUid,fromUid:$('transfer-from').value,toUid:$('transfer-to').value,amount:$('transfer-amount').value,occurredAt:new Date($('transfer-time').value).getTime(),note:$('transfer-note').value})));closeSheet();refresh();if(detail){detail.offset=0;renderDetail()}notify('转账已保存')}catch(error){saving=false;$('transfer-error').textContent=error.message;$('transfer-error').hidden=false}};
  if(uid)$('transfer-delete').onclick=()=>{showSheet('删除这笔转账？','<p class="sheet-copy">删除后将同时撤回两个账户的余额变动。</p><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="primary" id="transfer-delete-confirm">删除转账</button></div>');$('transfer-delete-confirm').onclick=()=>{try{parse(native.deleteTransfer(uid));closeSheet();refresh();if(detail){detail.offset=0;renderDetail()}notify('转账已删除')}catch(e){notify(e.message)}}};
 }
 function recordValuation(a,prefill=null){
  let mode='delta',snapshot=prefill;
  showSheet('记今日盈亏 / 更新市值',`<form id="valuation-form" class="transfer-form" data-val-account="${escapeText(a.uid)}"><p class="sheet-copy">仅更新「${escapeText(a.name)}」市值（当前 ${fmt(a.amountCents)}），不计入日常消费与月度预算。</p><button type="button" class="valuation-ocr-btn" id="val-ocr-btn">${icon('camera')} 从持仓截图识别（自动填市值 / 今日盈亏）</button><div class="segmented valuation-mode"><button type="button" data-val-mode="delta" class="active">按今日盈亏 (+/-)</button><button type="button" data-val-mode="market">按最新总市值</button></div><label id="val-label">今日盈亏（元，亏损填负号）<input id="val-input" inputmode="text" placeholder="如 +52.30 或 -18.40" required/></label><p id="val-preview" class="sheet-copy"></p><label>日期<input type="date" id="val-date" value="${localDateStr()}" required/></label><label>备注<input id="val-note" maxlength="200" placeholder="如：基金日收益 / 余额宝收益"/></label><p id="val-error" role="alert" hidden></p><div class="sheet-actions"><button type="button" onclick="closeSheet()">取消</button><button class="primary" type="submit">保存记录</button></div></form>`);
  const updatePreview=()=>{
   const raw=$('val-input').value.trim();
   if(!/^-?\d+(\.\d{1,2})?$/.test(raw)){$('val-preview').textContent='';return}
   const cents=Math.round(Number(raw)*100);
   if(mode==='delta')$('val-preview').textContent=`更新后总市值：¥ ${money(a.amountCents+cents)}`;
   else{$('val-preview').textContent=`自动计算今日盈亏：${fmtDelta(cents-a.amountCents)}`}
  };
  const applyMode=nextMode=>{
   mode=nextMode;
   $('sheet-content').querySelectorAll('[data-val-mode]').forEach(x=>x.classList.toggle('active',x.dataset.valMode===mode));
   $('val-label').childNodes[0].textContent=mode==='delta'?'今日盈亏（元，亏损填负号）':'当前最新总市值（元）';
   $('val-input').placeholder=mode==='delta'?'如 52.30 或 -18.40':'如 '+money(a.amountCents).replace(/,/g,'');
   if(snapshot){
    if(mode==='delta'&&snapshot.dailyDelta)$('val-input').value=snapshot.dailyDelta;
    else if(mode==='market'&&snapshot.marketValue)$('val-input').value=snapshot.marketValue;
   }
   updatePreview();
  };
  $('val-input').oninput=updatePreview;
  $('val-ocr-btn').onclick=()=>{if(!native?.importWealthImage){notify('请在 Android 应用中使用持仓截图识别');return}native.importWealthImage(a.uid)};
  $('sheet-content').querySelectorAll('[data-val-mode]').forEach(b=>b.onclick=()=>applyMode(b.dataset.valMode));
  if(snapshot){
   if(snapshot.dailyDelta){applyMode('delta');if(!$('val-note').value&&snapshot.marketValue)$('val-note').value=`持仓截图 · 持有 ¥${snapshot.marketValue}`}
   else if(snapshot.marketValue){applyMode('market');if(!$('val-note').value)$('val-note').value='持仓截图市值更新'}
  }
  $('valuation-form')._applySnapshot=data=>{
   snapshot=data;
   if(data.dailyDelta){applyMode('delta');if(data.marketValue)$('val-note').value=`持仓截图 · 持有 ¥${data.marketValue}`}
   else if(data.marketValue){applyMode('market');$('val-note').value='持仓截图市值更新'}
  };
  $('valuation-form').onsubmit=e=>{
   e.preventDefault();const raw=$('val-input').value.trim().replace(/^\+/,'');
   try{
    if(!native)throw Error('请在 Android 应用中记录盈亏');
    parse(native.saveValuation(JSON.stringify({accountUid:a.uid,date:$('val-date').value,note:$('val-note').value,...(mode==='delta'?{delta:raw}:{marketValue:raw})})));
    closeSheet();refresh();renderDetail();notify('盈亏已更新');
   }catch(err){$('val-error').textContent=err.message;$('val-error').hidden=false}
  };
 }
 function applySnapshot(data){
  if(!data)return;
  const form=$('valuation-form');
  if(form&&(!data.accountUid||form.dataset.valAccount===data.accountUid)&&typeof form._applySnapshot==='function'){
   form._applySnapshot(data);return;
  }
  const acc=find(data.accountUid)||accounts.find(a=>a.kind==='invest'||a.kind==='fund');
  if(acc)recordValuation(acc,data);
 }
 function manageRecurring(){
  if(!native){notify('请在 Android 应用中管理周期计划');return}
  const list=parse(native.recurringPlans()).plans||[];
  const nameOf=uid=>accounts.find(a=>a.uid===uid)?.name||'未知账户';
  showSheet('定投 / 周期扣款',`<p class="sheet-copy">到期自动生成账户转账或待确认账单。开启「按扣款通知匹配」后，会在收到真实扣款通知时按实际金额入账（适用每日限额/浮动扣款）。</p><div class="recurring-list">${list.map(p=>{
   const freqLabel=p.matchByNotification?'按扣款通知实扣匹配':p.frequency==='MONTHLY'?`每月${p.dayValue}日`:p.frequency==='BIWEEKLY'?`每两周周${'一二三四五六日'[p.dayValue-1]}`:`每周周${'一二三四五六日'[p.dayValue-1]}`;
   const route=p.kind==='TRANSFER'?`${escapeText(nameOf(p.fromUid))} → ${escapeText(nameOf(p.toUid))}`:`${escapeText(nameOf(p.fromUid))} · ${escapeText(p.category)}`;
   return `<div class="recurring-item${p.enabled?'':' paused'}"><div class="recurring-item-main"><b>${escapeText(p.name)} · ${p.matchByNotification?'上限 ':''}¥ ${money(p.amountCents)}</b><small>${route} · ${freqLabel}${!p.matchByNotification&&p.skipWeekend?' · 周末顺延':''}</small><small>${p.matchByNotification?`关键词：${escapeText(p.matchKeywords||p.name)}${p.lastRunDate?` · 上次：${escapeText(p.lastRunDate)}`:''}`:`下次执行：${escapeText(p.nextRunDate)}${p.lastRunDate?` · 上次：${escapeText(p.lastRunDate)}`:''}`}${p.enabled?'':' · 已暂停'}</small></div><div class="recurring-item-actions"><button type="button" data-plan-run="${p.uid}">立即执行</button><button type="button" data-plan-toggle="${p.uid}" data-enabled="${p.enabled}">${p.enabled?'暂停':'启用'}</button><button type="button" data-plan-edit="${p.uid}">编辑</button></div></div>`;
  }).join('')||'<p class="empty-state">还没有定投或周期扣款计划</p>'}</div><div class="sheet-actions"><button type="button" onclick="closeSheet()">关闭</button><button type="button" class="primary" id="new-recurring-plan">+ 新建计划</button></div>`);
  $('new-recurring-plan').onclick=()=>editRecurring();
  $('sheet-content').querySelectorAll('[data-plan-edit]').forEach(b=>b.onclick=()=>editRecurring(b.dataset.planEdit));
  $('sheet-content').querySelectorAll('[data-plan-toggle]').forEach(b=>b.onclick=()=>{try{parse(native.toggleRecurringPlan(b.dataset.planToggle,b.dataset.enabled!=='true'));refresh();manageRecurring()}catch(e){notify(e.message)}});
  $('sheet-content').querySelectorAll('[data-plan-run]').forEach(b=>b.onclick=()=>{try{parse(native.runRecurringPlanNow(b.dataset.planRun));refresh();manageRecurring();notify('已执行一期')}catch(e){notify(e.message)}});
 }
 function editRecurring(uid=''){
  const list=parse(native.recurringPlans()).plans||[];
  const existing=uid?list.find(p=>p.uid===uid):null;
  if(accounts.length===0){notify('请先添加账户');return}
  const fromDef=existing?.fromUid||accounts.find(a=>a.kind.startsWith('bank'))?.uid||accounts[0]?.uid;
  const toDef=existing?.toUid||accounts.find(a=>a.kind==='invest'&&a.uid!==fromDef)?.uid||accounts.find(a=>a.uid!==fromDef)?.uid||'';
  const opts=sel=>accounts.map(a=>`<option value="${a.uid}" ${a.uid===sel?'selected':''}>${escapeText(a.name)}</option>`).join('');
  showSheet(existing?'编辑周期计划':'新建定投 / 周期计划',`<form id="recurring-form" class="transfer-form"><label>计划名称<input id="rec-name" maxlength="40" value="${escapeText(existing?.name||'')}" placeholder="如：沪深300定投 / 公积金 / 房租" required/></label><label>计划类型<select id="rec-kind"><option value="TRANSFER">定投 / 资金转入（不计消费）</option><option value="EXPENSE">固定支出扣款（计入消费）</option></select></label><label>扣款账户<select id="rec-from">${opts(fromDef)}</select></label><label id="rec-to-wrap">转入账户<select id="rec-to">${opts(toDef)}</select></label><label id="rec-cat-wrap" hidden>支出分类<input id="rec-category" maxlength="40" value="${escapeText(existing?.category||'投资理财')}"/></label><label class="account-include"><span>按实扣通知匹配（适用每日限额/浮动扣款）</span><input id="rec-match-notif" type="checkbox" ${existing?.matchByNotification?'checked':''}/></label><label id="rec-keywords-wrap" ${existing?.matchByNotification?'':'hidden'}>匹配关键词（逗号分隔，扣款≤上限时按实扣转账）<input id="rec-keywords" maxlength="200" value="${escapeText(existing?.matchKeywords||'')}" placeholder="如：沪深300,蚂蚁财富,基金定投"/></label><label id="rec-amount-label">每期金额（元）<input id="rec-amount" inputmode="decimal" value="${existing?existing.amountCents/100:''}" placeholder="0" required/></label><div class="account-bank-fields" id="rec-schedule-wrap"><label>周期频率<select id="rec-freq"><option value="MONTHLY">每月</option><option value="BIWEEKLY">每两周</option><option value="WEEKLY">每周</option></select></label><label id="rec-day-label">执行日（1-31 / 周1-7）<input id="rec-day" type="number" min="1" max="31" value="${existing?.dayValue||10}" required/></label></div><label id="rec-next-wrap">下次执行日期<input id="rec-next" type="date" value="${existing?.nextRunDate||localDateStr()}" required/></label><label id="rec-weekend-wrap" class="account-include"><span>遇周六日顺延至周一</span><input id="rec-weekend" type="checkbox" ${existing?.skipWeekend!==false?'checked':''}/></label><label id="rec-auto-wrap" class="account-include" hidden><span>自动直接入账（关闭则待确认）</span><input id="rec-auto" type="checkbox" ${existing?.autoPost!==false?'checked':''}/></label><label>备注<input id="rec-note" maxlength="500" value="${escapeText(existing?.note||'')}" placeholder="可选"/></label><p id="rec-error" role="alert" hidden></p><div class="sheet-actions">${existing?'<button type="button" class="danger" id="rec-delete">删除</button>':'<button type="button" id="rec-back">返回</button>'}<button type="submit" class="primary">保存计划</button></div></form>`);
  $('rec-kind').value=existing?.kind||'TRANSFER';$('rec-freq').value=existing?.frequency||'MONTHLY';
  const syncKind=()=>{const exp=$('rec-kind').value==='EXPENSE';$('rec-to-wrap').hidden=exp;$('rec-cat-wrap').hidden=!exp;$('rec-auto-wrap').hidden=!exp};
  const syncFreq=()=>{const m=$('rec-freq').value==='MONTHLY';$('rec-day').max=m?'31':'7';if(!m&&Number($('rec-day').value)>7)$('rec-day').value='4';$('rec-day-label').childNodes[0].textContent=m?'每月几号（1-31）':'星期几（1周一..7周日）'};
  const syncMatch=()=>{const notif=$('rec-match-notif').checked;$('rec-keywords-wrap').hidden=!notif;$('rec-schedule-wrap').hidden=notif;$('rec-next-wrap').hidden=notif;$('rec-weekend-wrap').hidden=notif;$('rec-amount-label').childNodes[0].textContent=notif?'每期上限金额（元，实际按通知扣款）':'每期金额（元）'};
  $('rec-kind').onchange=syncKind;$('rec-freq').onchange=syncFreq;$('rec-match-notif').onchange=syncMatch;syncKind();syncFreq();syncMatch();
  if($('rec-back'))$('rec-back').onclick=manageRecurring;
  if($('rec-delete'))$('rec-delete').onclick=()=>{try{parse(native.deleteRecurringPlan(existing.uid));refresh();manageRecurring();notify('计划已删除')}catch(e){notify(e.message)}};
  $('recurring-form').onsubmit=e=>{
   e.preventDefault();
   try{
    parse(native.saveRecurringPlan(JSON.stringify({uid:existing?.uid||null,name:$('rec-name').value,kind:$('rec-kind').value,fromUid:$('rec-from').value,toUid:$('rec-kind').value==='TRANSFER'?$('rec-to').value:null,category:$('rec-category').value,amount:$('rec-amount').value,frequency:$('rec-freq').value,dayValue:Number($('rec-day').value),nextRunDate:$('rec-next').value,skipWeekend:$('rec-weekend').checked,autoPost:$('rec-auto').checked,enabled:existing?existing.enabled:true,lastRunDate:existing?.lastRunDate||null,note:$('rec-note').value,matchByNotification:$('rec-match-notif').checked,matchKeywords:$('rec-keywords').value})));
    refresh();manageRecurring();notify('周期计划已保存');
   }catch(err){$('rec-error').textContent=err.message;$('rec-error').hidden=false}
  };
 }
 function convertRecord(record){
  if(!record?.id||record.direction!=='EXPENSE'||record.refund){notify('仅普通支出账单可转为账户转账');return}
  if(accounts.length<2){notify('至少需要两个账户才能转为转账');return}
  const fromDef=record.accountUid||accounts.find(a=>a.isDefault)?.uid||accounts[0].uid;
  const toDef=accounts.find(a=>a.kind==='invest'&&a.uid!==fromDef)?.uid||accounts.find(a=>a.uid!==fromDef)?.uid;
  const opts=sel=>accounts.map(a=>`<option value="${a.uid}" ${a.uid===sel?'selected':''}>${escapeText(a.name)}</option>`).join('');
  showSheet('转为账户转账',`<form id="convert-transfer-form" class="transfer-form"><p class="sheet-copy">适合基金定投扣款、余额宝/理财转入等场景：将撤回本笔消费统计，改为从扣款账户转入目标账户（¥ ${money(record.amountCents)}）。</p><label>扣款账户<select id="conv-from">${opts(fromDef)}</select></label><label>转入账户<select id="conv-to">${opts(toDef)}</select></label><p id="conv-error" role="alert" hidden></p><div class="sheet-actions"><button type="button" onclick="closeSheet()">取消</button><button type="submit" class="primary">确认转为转账</button></div></form>`);
  $('convert-transfer-form').onsubmit=e=>{
   e.preventDefault();
   try{
    if(!native)throw Error('请在 Android 应用中操作');
    parse(native.convertRecordToTransfer(record.id,$('conv-to').value,$('conv-from').value));
    closeSheet();refresh();cancelEditor(true);notify('已转为账户转账');
   }catch(err){$('conv-error').textContent=err.message;$('conv-error').hidden=false}
  };
 }
 function state(){return detail?{uid:detail.uid,month:detail.month,filter:detail.filter}:null}
 function restore(value){if(!value||!find(value.uid))return;detail={uid:value.uid,month:/^\d{4}-\d{2}$/.test(value.month)?value.month:localMonth(Date.now()),filter:['all','expense','income','transfer'].includes(value.filter)?value.filter:'all',rows:[],offset:0};renderDetail()}
 function init(){$('add-account').innerHTML=icon('plus')+'<span>添加账户</span>';assets()}
 return {assets,edit,open,choose,symbol,parse,init,state,restore,renderDetail,convertRecord,manageRecurring,applySnapshot};
})();
