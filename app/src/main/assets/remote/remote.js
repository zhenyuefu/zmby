'use strict'
const main = document.querySelector('main')
const notice = document.querySelector('#notice')
const params = new URLSearchParams(location.hash.slice(1))
const fromBrowser = params.get('browser') === '1'
// A refresh of the issuing tab must not redeem its own one-time link.
const issuedHere = history.state?.issued && sessionStorage.token
let credential = issuedHere ? null : params.get('token')
let token = credential || sessionStorage.token
let link = issuedHere ? location.href : '', linkTimer, linkExpires
if (!issuedHere) history.replaceState(null, '', '/')
let seq = Number(sessionStorage.seq || 0)
let screen = 'connecting', status = {}, busy = false, generation = 0, timer, messageTimer
let term = sessionStorage.term || '', filter = '全部', results, work, seasons, season, episodes, episode
let movie, version, draft, marks, danmu, side, source, origin
const labels = {search:'搜索资源', episodes:'选集', versions:'选片', tracks:'音轨与字幕',
  danmu:'选择弹幕', marks:'片头片尾', source:'标记来源', device:'连接设备'}
const escape = value => String(value ?? '').replace(/[&<>"']/g, c =>
  ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))
const join = (...parts) => parts.filter(Boolean).join(' · ')
function clock(ms) {
  if (ms == null) return '未标记'
  const s = Math.floor(ms / 1000)
  return [Math.floor(s / 60), s % 60].map(n => String(n).padStart(2, '0')).join(':')
}
function message(text) {
  clearTimeout(messageTimer)
  notice.textContent = text
  messageTimer = setTimeout(() => notice.textContent = '', 3000)
}
function setLink(code, expires = Date.now() + 300000) {
  clearTimeout(linkTimer)
  linkExpires = expires
  link = code && expires > Date.now() ? location.origin + '/#token=' + encodeURIComponent(code) + '&browser=1' : ''
  history.replaceState({picker:history.state?.picker, issued:!!link, expires}, '', link || '/')
  if (link) linkTimer = setTimeout(() => {
    setLink(null)
    if (screen === 'device') render()
  }, expires - Date.now())
}
async function copyLink() {
  const field = main.querySelector('#browser-link')
  if (!field || !link) return
  field.focus()
  field.select()
  field.setSelectionRange(0, field.value.length)
  try {
    // Clipboard API may be unavailable on a LAN HTTP origin.
    if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(link)
    else if (!document.execCommand('copy')) throw Error()
    message('链接已复制，请粘贴到浏览器打开')
  } catch (_) { message('请长按链接手动复制') }
}
function offline() {
  setLink(null)
  generation++
  clearTimeout(timer)
  screen = 'offline'
  busy = false
  message('')
  render()
}
async function request(op, args = {}) {
  const id = generation
  const abort = new AbortController()
  const timeout = setTimeout(() => abort.abort(), ['status','key','control'].includes(op) ? 4500 : 43000)
  try {
    sessionStorage.seq = String(++seq)
    const response = await fetch('/api', {method:'POST', signal:abort.signal,
      headers:{'Content-Type':'application/json', Authorization:'Bearer ' + token},
      body:JSON.stringify({op,seq,...args})})
    if (!response.ok) throw Error()
    const data = await response.json()
    if (id !== generation) throw Error()
    return data
  } catch (e) {
    if (id === generation) offline()
    throw e
  } finally { clearTimeout(timeout) }
}
async function api(op, args) {
  const data = await request(op, args)
  if (data.error) { message(data.error); throw Error(data.error) }
  return data
}
async function poll(connect = false) {
  clearTimeout(timer)
  try {
    if (!token) return offline()
    status = await api('status',{seen})
    if (connect) { busy = false; go('remote') }
    else if (screen === 'remote' && !busy) render()
    else if (screen === 'versions') playbackButton()
    const dest = status.destination
    if (dest && dest.id !== seen && status.ready && !busy) {
      busy = true
      try {
        await openSettings(dest)
        seen = dest.id
      } finally { busy = false }
    }
  } catch (_) { /* Request errors are shown by api(). */ }
  finally { if (screen !== 'offline') timer = setTimeout(poll, 2000) }
}
async function connect() {
  generation++
  try {
    if (credential && token === credential) {
      const paired = await api('pair',{browser:fromBrowser})
      token = paired.token
      credential = null
      sessionStorage.token = token
      setLink(paired.browserToken)
    }
    await poll(true)
  } catch (_) { offline() }
}
function go(next) {
  if (screen === 'remote' && next !== 'remote' && !history.state?.picker) {
    history.replaceState(null, '', '/')
    history.pushState({picker:true}, '', '/')
  }
  screen = next
  if (link && !history.state?.issued) history.replaceState({...history.state,issued:true,expires:linkExpires}, '', link)
  render()
  const pane = main.querySelector('.content')
  if (pane) pane.scrollTop = 0
  window.scrollTo(0, 0)
}
// Keep browser Back inside the picker, discarding the open draft like its back arrow.
window.addEventListener('popstate', () => {
  // Pasting another invitation into this tab may only change the fragment.
  if (location.href !== link && location.hash.startsWith('#token=')) {
    history.replaceState(null, '', location.href)
    location.reload()
    return
  }
  if (['remote','connecting','offline'].includes(screen)) return
  if (!busy) run('back')
  if (screen !== 'remote') history.pushState({...history.state,picker:true}, '', location.href)
})
function back() {
  if (settingsPages[screen]) return settingsBack()
  const parent = {device:'remote', search:'remote', episodes:'search', versions:origin,
    tracks:'versions', danmu:'versions', marks:'versions', source:'marks'}
  go(parent[screen] || 'remote')
}
function button(action, html, cls = '', disabled = false, aria = '') {
  return '<button data-action="' + action + '" class="' + cls + '"' + (disabled ? ' disabled' : '') +
    (aria ? ' aria-label="' + aria + '"' : '') + '>' + html + '</button>'
}
function tile(action, title, detail, end = '›', selected = false) {
  return button(action, '<span>' + escape(title) + (detail ? '<small>' + escape(detail) + '</small>' : '') +
    '</span><span>' + escape(selected ? '✓ ' + end : end) + '</span>', 'tile' + (selected ? ' selected' : ''))
}
function group(html) { return '<div class="group">' + html + '</div>' }
function footer(action, text, disabled = false, hint = '') {
  return '<footer>' + (hint ? '<p>' + escape(hint) + '</p>' : '') + button(action, escape(text), 'primary', disabled) + '</footer>'
}
function form(value, placeholder) {
  return '<form><input type="search" required maxlength="100" aria-label="' + placeholder + '" placeholder="' +
    placeholder + '" value="' + escape(value) + '"><button>搜索</button></form>'
}
function tabs(items, action, chosen) {
  return '<div class="tabs">' + items.map((t,i) => button(action + ':' + i, escape(t), i === chosen ? 'selected' : '')).join('') + '</div>'
}
function progress(pos, duration) {
  return '<progress max="' + Number(duration || 1) + '" value="' + Number(pos || 0) + '"></progress>'
}
function remote() {
  const c = status.current
  const key = (name, icon, label, cls) => button('key:' + name, icon, cls, !status.ready, label)
  const card = c ? button('current', escape(c.title) + (c.duration ? progress(c.position, c.duration) +
    '<small>' + clock(c.position) + '<span>' + clock(c.duration) + '</span></small>' : '<small>播放设置 ›</small>'), 'now') :
    '<div class="idle">当前无正在播放的内容<small>可使用方向键浏览电视上的 zmby</small></div>'
  const controls = !c ? '' : (!c.seek && !c.pause ? '<p>当前播放器暂不可控</p>' :
    '<div class="row">' + (c.seek ? button('control:rewind','↶ 10 秒') : '') +
    (c.pause ? button(c.playing ? 'control:pause' : 'control:resume', c.playing ? '暂停' : '播放') : '') +
    (c.seek ? button('control:forward','10 秒 ↷') : '') + '</div>')
  return card +
    '<div class="pad"><i></i>' + key('up','⌃','上') + '<i></i>' + key('left','‹','左') +
    key('ok','确定','确定','ok') + key('right','›','右') + '<i></i>' + key('down','⌄','下') + '</div>' +
    '<div class="row">' + key('back','<b>↶</b>返回','返回') + key('home','<b>⌂</b>首页','首页') +
    key('menu','<b>≡</b>菜单','菜单') + '</div><p>方向键仅控制前台 zmby</p>' + controls
}
const filters = ['全部','剧集','电影','纪录片']
function search() {
  let html = form(term,'片名、拼音或首字母') + tabs(filters,'filter',filters.indexOf(filter))
  if (results) {
    if (results.suggestions.length) html += '<div class="tabs">' + results.suggestions.map((s,i) =>
      button('suggest:' + i,escape(s))).join('') + '</div>'
    const rows = results.results.map((r,i) => filter === '全部' || filter === r.kind ?
      tile('work:' + i, r.title, join(r.kind,r.year), join(r.count && r.count + ' 个版本',r.sources + ' 个来源')) : '').filter(Boolean)
    html += '<p>已查完 ' + results.returned + ' / ' + results.total + ' 台服务器 · ' + rows.length + ' 部</p>'
    if (results.returned < results.total) html += button('retry','部分来源连接失败 · 点按重试')
    html += rows.length ? group(rows.join('')) : '<p>没有结果，换个片名或拼音试试</p>'
  }
  return html + footer('back','返回遥控器')
}
function discsOnly() { return episodes.length > 0 && episodes.every(e => e.disc) }
function episodeList() {
  const discs = discsOnly()
  const heading = discs ? '选择光盘 · 共 ' + episodes.length + ' 盘' :
    '选择集数 · 共 ' + episodes.length + (episodes.some(e => e.range || e.disc) ? ' 项' : ' 集')
  return '<h2>' + escape(work.title) + '</h2>' + tabs(seasons.map(s => s.title),'season',seasons.indexOf(season)) +
    '<h2>' + heading + '</h2><div class="grid' + (discs ? ' discs' : '') + '">' +
    episodes.map((e,i) => button('episode:' + i, escape(e.title), e === episode ? 'selected' : '')).join('') +
    '</div>' + footer('select',episode ? '选择' + season.title + (episode.disc ? episode.title : '第 ' + episode.title + ' 集') : '暂无可用集数', !episode)
}
function trackTitle() {
  return join(version.audios.find(t => t.id === version.audio)?.title,
    version.sub === version.off ? '关闭字幕' : version.subs.find(t => t.id === version.sub)?.title) || '跟随服务器'
}
function versions() {
  return '<div class="hero"><strong>' + escape(join(movie.title,version.remaining)) + '</strong>' + (origin === 'episodes' ? button('back',discsOnly() ? '选盘' : '选集') : '') + '</div>' +
    '<h2>选择版本 · ' + movie.versions.length + '</h2>' + group(movie.versions.map((v,i) =>
      tile('version:' + i,v.quality,join(v.server,v.size),v.badges,v === version)).join('')) +
    group(tile('tracks','音轨与字幕','',trackTitle() + ' ›') +
      tile('danmu','弹幕','',(marks?.danmu === false ? '关闭' : version.danmu || '选择来源') + ' ›') +
      tile('marks','片头片尾','',marks ? clock(marks.intro.time) + ' / ' + clock(marks.credits.time) + ' ›' : '设置 ›')) +
    (version.remaining ? '<p>点按下方按钮将复用' + escape(status.tv) + '本机进度续播（' + escape(version.remaining) + '）。若电视正在播放，需先退出当前播放。</p>' : '') +
    footer('play','在' + status.tv + '上播放')
}
function playbackButton() {
  const play = main.querySelector('[data-action="play"]')
  if (!play) return
  play.disabled = !status.ready
  if (play.disabled) play.textContent = status.current ? '请先退出当前播放' : '请先回到电视上的 zmby'
  else if (!play.querySelector('span')) play.innerHTML = '在<span>' + escape(status.tv) + '</span>上播放'
}
function tracks() {
  function list(title, kind, items) {
    return '<h2>' + title + '</h2>' + group(items.map((t,i) => tile(kind + ':' + i, t.title, t.detail, '', t.id === draft[kind])).join('') ||
      '<p>跟随服务器</p>')
  }
  return tile('back',version.quality,join(version.server,version.size),'') +
    list('音轨','audio',version.audios) + list('字幕','sub',version.subs) +
    tile('off','关闭字幕','','',draft.sub === version.off) + footer('saveTracks','完成')
}
function danmuPanel() {
  let html = tile('toggle','显示弹幕','下次播放生效',danmu.enabled ? '开启' : '关闭',danmu.enabled)
  if (!danmu.available) return html + '<p>请先在电视设置中配置弹幕服务</p>' + footer('saveDanmu','完成')
  html += form(danmu.term,'搜索弹幕') + '<h2>匹配来源</h2>'
  if (danmu.warning) html += '<p>' + escape(danmu.warning) + '</p>'
  const manual = danmu.pick == null ? danmu.manual : danmu.pick !== 0
  html += tile('auto','自动匹配','按所选版本的季集信息匹配','',!manual)
  if (danmu.label && danmu.pick == null && !danmu.group) html += '<p>当前 · ' + escape(danmu.label) + '</p>'
  if (danmu.groups) {
    html += group(danmu.groups.map((g,i) => tile('pick:' + i,g.title,g.options.length + ' 条分集','',danmu.group === g)).join('') ||
      '<p>未找到弹幕，请换个名称</p>')
    if (danmu.group) {
      const list = danmu.group.options
      const index = list.findIndex(t => t.pick === danmu.pick)
      html += '<h2>匹配分集</h2><select aria-label="匹配分集"><option disabled ' + (index < 0 ? 'selected' : '') +
        '>请选择分集</option>' + list.map((t,i) => '<option value="' + i + '"' + (i === index ? ' selected' : '') +
          '>' + escape(t.episode || '分集 ' + (i + 1)) + '</option>').join('') + '</select>' +
        '<div class="steps">' + button('offset:' + (index-1),'上一集','',index <= 0) +
        button('offset:' + (index+1),'下一集','',index < 0 || index === list.length - 1) + '</div>'
    }
  }
  return html + footer('saveDanmu','完成',!!danmu.group && !danmu.pick,danmu.number ? '本季后续集沿用手选来源与集号偏移，编号不明确时需重新选择。' : '')
}
const kinds = {intro:'片头结束',credits:'片尾开始'}
function sourceChoices(kind) {
  const mark = marks[kind]
  const inherited = !draft.season && mark.season !== 'auto'
  const all = [{id:'auto',title:inherited ? '跟随本季' : '自动选择',time:inherited ? seasonDraft(kind,true).time : mark.auto},...mark.sources]
  if (marks.local) all.push({id:'manual',title:'手动',time:draft[kind].time})
  return all
}
function marksPanel() {
  let html = '<section class="card">播放时间轴' + progress(marks.last, marks.duration) +
    '<small>上次停止 ' + clock(marks.last) + ' / ' + clock(marks.duration) + '</small></section>'
  for (const kind of Object.keys(kinds)) {
    const mark = draft[kind]
    const label = sourceChoices(kind).find(s => s.id === mark.choice)?.title || '来源暂不可用'
    html += '<section class="card">' + tile('edit:' + kind,kinds[kind],null,label + ' ›') +
      '<div class="steps">' + button('minus:' + kind,'−10 秒','',!marks.local) + '<strong>' + clock(mark.time) +
      '</strong>' + button('plus:' + kind,'+10 秒','',!marks.local) + '</div></section>'
  }
  if (marks.seasonable) html += '<h2>应用范围</h2>' + tabs(['本集','本季全部'],'scope',Number(draft.season))
  return html + footer('saveMarks','保存标记',false,marks.local ?
    '微调会改为手动标记。本集指定的标记优先，返回放弃修改。' : '电视已停用本地手动来源')
}
function sourcePanel() {
  return '<h2>' + kinds[side] + ' · 选择标记来源</h2>' + group(sourceChoices(side).map((s,i) =>
    tile('source:' + i,s.title,s.id === 'manual' ? '在片头片尾页微调时间' :
      s.start != null ? clock(s.start) + ' – ' + clock(s.end) : clock(s.time),'',s.id === source.id)).join('')) +
    footer('confirm','确认来源',false,'指定来源没有可用标记时，按来源顺序自动补齐。')
}
function devicePanel() {
  const field = link ? '<textarea id="browser-link" rows="3" readonly aria-label="一次性链接">' + escape(link) + '</textarea>' :
    '<p>请重新生成链接</p>'
  return '<section class="card">已连接 · ' + escape(status.tv) + '</section>' +
    '<section class="card transfer"><h2>在浏览器中打开</h2>' +
    '<p>点右上角菜单，选择「在浏览器中打开」，或复制链接粘贴到系统浏览器。</p>' +
    field + '<div class="row">' + button('copyLink','复制链接','primary',!link) + button('renew','重新生成') + '</div>' +
    '<small>一次性链接 5 分钟内有效，请勿分享。新页面连接成功后，当前页面会断开。</small></section>' +
    '<footer>' + button('disconnect','断开连接') + '</footer>'
}
function render() {
  const tv = escape(status.tv || '电视')
  const oldScroll = main.querySelector('.content')?.scrollTop || 0
  main.className = screen === 'remote' ? 'remote' : screen === 'offline' ? '' : 'editor'
  if (screen === 'offline') {
    main.innerHTML = '<header><strong class="brand">zmby</strong>未连接</header><section class="empty"><h1>与' +
      tv + '的连接已断开</h1><p>请确认电视已打开 zmby，且手机与电视连接到同一局域网。重连不会补发断线期间的按键。</p>' +
      button('connect','重新连接','primary') + '<p>在电视「设置 › 网络 › 手机连接」重新扫码即可，无需先断开。</p></section>'
    return
  }
  const settingsMode = !!settingsPages[screen]
  const header = screen === 'remote' || settingsMode ? '<strong class="brand">zmby</strong>' :
    button('back','‹','back',false,'返回') + '<h1>' + (screen === 'episodes' && discsOnly() ? '选盘' : escape(labels[screen] || settingsLabels[screen])) + '</h1>'
  const pages = {remote,search,episodes:episodeList,versions,tracks,danmu:danmuPanel,marks:marksPanel,source:sourcePanel,
    device:devicePanel,...settingsPages}
  main.innerHTML = '<header>' + header + button('device',tv,'device') + '</header>' +
    tabs(['遥控','选片','设置'],'nav',settingsPages[screen] ? 2 : ['remote','device'].includes(screen) ? 0 : 1) +
    (settingsMode && screen !== 'settings' ? '<div class="row subhead">'+button('back','‹','back',false,'返回')+
      '<h1>'+escape(settingsLabels[screen])+'</h1>'+(screen === 'webDav' ? '<small>'+escape(server.name)+'</small>':'')+'</div>' : '') +
    '<div class="content">' + (['tracks','marks','source','danmu'].includes(screen) ? '<p>' + escape(movie.title) + '</p>' : '') + pages[screen]() + '</div>'
  const pane = main.querySelector('.content')
  if (settingsMode) pane.classList.add('preferences')
  if (screen === 'remote') pane.replaceWith(...pane.childNodes)
  else {
    const controls = pane.querySelector('footer')
    if (controls) main.append(controls)
    const active = pane.querySelector('.strip .selected')
    if (active) active.scrollIntoView({block:'nearest',inline:'nearest'})
    pane.scrollTop = oldScroll
  }
  playbackButton()
}

async function query(text) {
  if (!text.trim()) return
  term = text.trim()
  sessionStorage.term = term
  results = null
  message('正在查询服务器…')
  results = await api('search',{term})
  message('')
  render()
}
async function chooseSeason(s) {
  const list = await api('episodes',{season:s.season})
  season = s
  episodes = list.episodes
  episode = episodes[0]
  go('episodes')
}
const selected = (op, args) => api(op,{version:version.version,...args})
async function chooseVersion(v) {
  version = v
  marks = null
  render()
  marks = await selected('marks')
  render()
}
async function openMovie(op, args) {
  const item = await api(op,args)
  origin = screen
  movie = item
  version = item.versions[0]
  marks = null
  go('versions')
  await chooseVersion(version)
}
function seasonDraft(kind, season) {
  const m = marks[kind]
  if (!season) return {choice:m.choice,time:m.time}
  const time = m.seasonTime ?? m.sources.find(s => s.id === m.season)?.time ?? m.auto
  return {choice:m.season,time}
}
function editMarks() {
  draft = {season:false}
  for (const k of Object.keys(kinds)) draft[k] = seasonDraft(k, false)
  go('marks')
}
function adjust(kind, change) {
  const duration = marks.duration
  const minimum = kind === 'credits' && duration ? Math.floor(duration / 2) : 1000
  const start = kind === 'credits' && duration ? duration : 0
  const time = Math.max(minimum, Math.min((draft[kind].time ?? start) + change, duration ? duration-1 : Infinity))
  draft[kind] = {choice:'manual',time,dirty:true}
}
async function act(action, arg) {
  const i = Number(arg)
  switch (action) {
    case 'connect': return connect()
    case 'disconnect':
      try { await api('disconnect') } finally { sessionStorage.removeItem('token'); token = null; offline() }
      return
    case 'key': return api('key',{key:arg})
    case 'control':
      await api('control',{action:arg,id:status.current.id})
      return
    case 'back': return back()
    case 'device':
      if (!link || Date.now() >= linkExpires) setLink((await api('browserLink')).browserToken)
      return go('device')
    case 'copyLink': return copyLink()
    case 'renew':
      setLink((await api('browserLink')).browserToken)
      message('已生成新链接，旧链接已失效')
      break
    case 'search': return go('search')
    case 'filter': filter = filters[i]; break
    case 'retry': return query(term)
    case 'suggest': return query(results.suggestions[i])
    case 'work':
      work = results.results[i]
      if (!work.series) return openMovie('versions',{work:work.work})
      seasons = (await api('seasons',{work:work.work})).seasons
      if (!seasons.length) return message('没有可用的季')
      return chooseSeason(seasons[0])
    case 'season': return chooseSeason(seasons[i])
    case 'episode': episode = episodes[i]; break
    case 'select': return openMovie('versions',{episode:episode.episode})
    case 'current': return openMovie('current',{id:status.current.id})
    case 'version': return chooseVersion(movie.versions[i])
    case 'play':
      await selected('play',{audio:version.audio,sub:version.sub})
      status.ready = false
      go('remote')
      return message('已请求电视播放')
    case 'tracks': draft = {audio:version.audio,sub:version.sub}; return go('tracks')
    case 'audio': draft.audio = version.audios[i].id; break
    case 'sub': draft.sub = version.subs[i].id; break
    case 'off': draft.sub = version.off; break
    case 'saveTracks': Object.assign(version,draft); return back()
    case 'danmu':
      danmu = await selected('danmu')
      version.danmu = !danmu.enabled ? '关闭' : danmu.manual ? '手动选择' : '自动匹配'
      return go('danmu')
    case 'toggle': danmu.enabled = !danmu.enabled; break
    case 'auto': danmu.pick = 0; delete danmu.group; break
    case 'pick': {
      danmu.group = danmu.groups[i]
      const matches = danmu.group.options.filter(t => t.number === danmu.number)
      danmu.pick = matches.length === 1 ? matches[0].pick :
        danmu.group.options.length === 1 ? danmu.group.options[0].pick : undefined
      render()
      main.querySelector('select').scrollIntoView({block:'nearest'})
      return
    }
    case 'offset': danmu.pick = danmu.group.options[i].pick; break
    case 'saveDanmu': {
      const r = await selected('saveDanmu',{enabled:danmu.enabled,pick:danmu.pick})
      const manual = danmu.pick == null ? danmu.manual : danmu.pick !== 0
      movie.versions.forEach(v => delete v.danmu)
      if (marks) marks.danmu = danmu.enabled
      version.danmu = !danmu.enabled ? '关闭' : manual ? '手动选择' : '自动匹配'
      message(r.season ? '已保存本季来源和偏移' : '已保存，下次播放生效')
      return back()
    }
    case 'marks': if (!marks) marks = await selected('marks'); return editMarks()
    case 'scope':
      draft.season = !!i
      for (const k of Object.keys(kinds)) if (!draft[k].dirty) draft[k] = seasonDraft(k, draft.season)
      break
    case 'edit':
      side = arg
      source = sourceChoices(side).find(s => s.id === draft[side].choice) || sourceChoices(side)[0]
      return go('source')
    case 'source': source = sourceChoices(side)[i]; break
    case 'confirm':
      draft[side] = {choice:source.id,time:source.time,dirty:true}
      return back()
    case 'minus': adjust(arg,-10000); break
    case 'plus': adjust(arg,10000); break
    case 'saveMarks': {
      const edits = {season:draft.season}
      for (const k of Object.keys(kinds)) if (draft[k].dirty) edits[k] = draft[k]
      if (Object.keys(edits).length > 1) await selected('saveMarks',edits)
      marks = await selected('marks')
      return back()
    }
    case 'submit': {
      const text = main.querySelector('input').value.trim()
      if (!text) return
      if (screen === 'search') return query(text)
      const data = await selected('findDanmu',{term:text})
      danmu.term = text
      danmu.groups = data.groups
      delete danmu.group
      delete danmu.pick
      break
    }
    default: return settingsAction(action,i)
  }
  render()
}
async function run(action) {
  if (busy || !action) return
  if (screen !== 'offline' && !navigator.onLine) return offline()
  busy = true
  const id = generation
  const wait = setTimeout(() => { if (id === generation) message('正在加载…') }, 600)
  try { await act(...action.split(':')) }
  catch (e) { if (screen !== 'offline' && !notice.textContent) message('未能完成，请重试') }
  finally {
    clearTimeout(wait)
    if (id === generation || screen === 'offline') busy = false
    if (notice.textContent === '正在加载…') message('')
  }
}
main.addEventListener('click',e => run(e.target.closest('button')?.dataset.action))
main.addEventListener('submit',e => { e.preventDefault(); run('submit') })
main.addEventListener('change',e => {
  if (e.target.tagName === 'SELECT') run((e.target.dataset.key || 'offset') + ':' + e.target.value)
})
main.addEventListener('input',e => {
  if (e.target.tagName !== 'INPUT') return
  if (screen === 'search') term = e.target.value
  if (screen === 'danmu') danmu.term = e.target.value
})
if (issuedHere) setLink(params.get('token'), history.state.expires)
window.addEventListener('offline', offline)
window.addEventListener('pagehide', () => { generation++; clearTimeout(timer) })
window.addEventListener('pageshow', e => { if (e.persisted) offline() })
connect()
