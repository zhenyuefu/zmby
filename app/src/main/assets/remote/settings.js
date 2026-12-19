'use strict'
// Settings use the controller's authenticated command queue, including the embedded import form.
let config, server, libraries, sources, editing, order, section, seen
const settingsPages = {settings:settingsIndex, section:sectionPage, editSetting:settingForm, server:serverPage,
  webDav:davForm, libraries:libraryPage, sources:sourcePage, line:lineForm, custom:customForm,
  import:transferPage, backup:transferPage}
const settingsLabels = {settings:'设置', server:'服务器', webDav:'WebDAV 映射', libraries:'媒体库',
  line:'添加线路', custom:'自定义 UA', import:'添加服务器', backup:'备份与恢复'}
function manageRequest(path, options = {}) {
  if (!['import','backup'].includes(screen) ||
      !['/manage','/manage/parse','/manage/ping','/manage/backup','/manage/restore/preview','/manage/restore'].includes(path))
    throw Error('请重新打开设置')
  sessionStorage.seq = String(++seq)
  return fetch(path,{method:'POST',body:options.body,redirect:'error',
    headers:{...options.headers,Authorization:'Bearer ' + token,'X-Command':String(seq)}})
}
function transferPage() {
  return '<iframe title="添加服务器与备份" src="/manage#' + (screen === 'backup' ? 'backup' : 'add') + '"></iframe>'
}
async function openSettings(dest = {}) {
  config = await api('settings')
  if (dest.server) {
    server = await api('serverSettings',{server:dest.server})
    if (dest.page === 'webDav') return go('webDav')
    if (dest.field === 'UserAgent') return go('custom')
    if (dest.field === 'ServerLine') return go('line')
    return go('server')
  }
  if (dest.page === 'field') {
    const item = config.settings.find(x => x.field === dest.field)
    if (item) return editSetting(item)
  }
  go(['import','backup'].includes(dest.page) ? dest.page : 'settings')
}
function settingsBack() {
  switch (screen) {
    case 'webDav': case 'line': case 'custom': case 'libraries': return go('server')
    case 'editSetting': return go('section')
    case 'settings': return go('remote')
    default: return openSettings()
  }
}
const groups = () => [...new Set(config.settings.map(r => r.group))]
function settingsIndex() {
  return '<h2>服务器与 WebDAV 直达</h2>' + group(config.servers.map((s,i) =>
    tile('quickDav:'+i,s.name+' · WebDAV',s.enabled ? '':'服务器已停用',
      (s.dav == null ? '未配置':s.dav ? '已启用':'已停用')+' ›')).join('') +
    (config.servers.length ? tile('server:0','全部服务器与线路','启用、媒体库、线路与服务器偏好',config.servers.length+' 台 ›'):'') +
    tile('import','添加服务器','手动输入、批量导入或重新登录')) +
    '<h2>偏好设置</h2>' + group(groups().map((g,i) => tile('section:'+i,g)).join('')) +
    '<h2>数据来源</h2>' + group(config.features.map((f,i) => tile('feature:'+i,f.name)).join('')) +
    '<h2>数据管理</h2>' + tile('backup','备份与恢复','需要在电视上确认')
}
function summary(r) {
  if (r.secret) return r.configured ? '已配置':'未设置'
  if (r.type === 'switch') return r.value ? '开启':'关闭'
  if (r.type === 'order') return '调整顺序'
  return r.options.find(o => o.id === String(r.value))?.name || String(r.value) || '未设置'
}
function sectionPage() {
  return group(config.settings.map((r,i) => r.group !== section ? '' :
    tile('setting:'+i,r.label,'',summary(r),r.type === 'switch' && r.value)).join(''))
}
function editSetting(item) {
  editing = item
  section = settingsLabels.section = item.group
  settingsLabels.editSetting = item.label
  if (item.type === 'order') order = item.value.split(',').map(id => item.options.find(x => x.id === id)).filter(Boolean)
  go('editSetting')
}
const fieldValue = id => main.querySelector('#'+id).value
function field(id, label, value = '', hint = '', type = 'text') {
  return '<label>' + escape(label) + '<input id="' + id + '" autocomplete="off" autocapitalize="none" spellcheck="false" type="' +
    type + '" value="' + escape(value) + '" placeholder="' + escape(hint) + '"></label>'
}
function moves(key,i,size) {
  return button(key+'Up:'+i,'↑','',i===0,'上移') + button(key+'Down:'+i,'↓','',i===size-1,'下移')
}
function settingForm() {
  const r = editing
  if (r.type === 'choice') return group(r.options.map((o,i) => tile('option:'+i,o.name,'','',String(r.value) === o.id)).join(''))
  if (r.type === 'order') return group(order.map((v,i) =>
    '<div class="row"><strong>'+escape(v.name)+'</strong>'+moves('order',i,order.length)+'</div>').join('')) + footer('savePref','保存顺序')
  return field('pref',r.label,r.value,r.secret && r.configured ? '已配置，请输入新值':'',
    r.secret ? 'password':r.type === 'number' ? 'number':'text') +
    (r.secret && r.configured ? button('clearPref','清除已保存的值','danger'):'') + footer('savePref','保存')
}
function serverPage() {
  const s = server
  const i = config.servers.findIndex(x => x.id === s.server)
  function choices(key,label,items) {
    return '<label>'+label+'<select data-key="'+key+'">'+items.map((x,j) =>
      '<option value="'+j+'"'+(s[key] === j ? ' selected':'')+'>'+escape(x)+'</option>').join('')+'</select></label>'
  }
  return '<div class="strip">'+tabs(config.servers.map(x=>x.name),'server',i)+'</div>' +
    group(tile('enabled','启用服务器','',s.enabled?'开启':'关闭',s.enabled) +
      tile('dav','WebDAV 映射',s.dav ? s.dav.prefix:'未配置',s.dav ? s.dav.enabled?'已启用 ›':'已停用 ›':'›') +
      tile('libs','媒体库','首页与搜索')) +
    '<h2>线路</h2>' + group(tile('fastest','自动选择最快线路','',s.fastest?'开启':'关闭',s.fastest) +
      s.lines.map((l,j) => '<div class="row">'+tile('lineSelect:'+j,l.name || l.host,l.name ? l.host:'','',s.line===l.id) +
        button('proxy:'+j,l.proxy?'代理开':'代理关',l.proxy?'selected':'')+'</div>').join('') + button('line','添加线路')) +
    '<h2>服务器偏好</h2>' + choices('sync','收藏同步',s.syncOptions) + choices('profile','取流策略',s.profiles) +
    choices('pinyin','拼音搜索',['自动','开启','关闭']) + choices('ua','User-Agent',s.uaOptions) +
    tile('custom','自定义 User-Agent',s.custom) +
    '<div class="row"><strong>服务器排序</strong>'+moves('server',i,config.servers.length)+'</div>'
}
function davForm() {
  const d = server.dav
  return '<p class="advice">建议使用 HTTPS 和只读账号。更改目录或用户名时请重新填写密码。</p>' +
    '<label class="row card"><span>启用 WebDAV 映射<small>匹配路径时直接读取 NAS，失败不自动换源</small></span>' +
    '<input type="checkbox" id="enabled" '+(!d || d.enabled ? 'checked':'')+'></label>' +
    field('prefix','Emby 路径前缀',d?.prefix,'/media') +
    field('directory','WebDAV 目录地址',d?.directory,'https://nas.example.org/media/','url') +
    field('username','用户名',d?.username) + field('password','密码','',d?'留空沿用原密码':'请输入密码','password') +
    '<footer><div class="row">'+button('saveDav','保存映射','primary')+
    (d ? button('removeDav','移除','danger'):'')+'</div></footer>'
}
function lineForm() {
  return '<h2>'+escape(server.name)+'</h2>'+ field('address','线路地址','','https://emby.example.org','url') +
    field('lineName','线路名称（可选）') + footer('addLine','添加线路')
}
function customForm() {
  return field('custom','User-Agent',server.custom)+footer('saveCustom','保存并使用')
}
function libraryPage() {
  return group(libraries.map((l,i) => '<div class="row"><strong>'+escape(l.name)+'</strong>'+
    button('home:'+i,'首页',l.home?'selected':'')+button('searchLib:'+i,'搜索',l.search?'selected':'')+'</div>').join('') || '<p>暂无媒体库</p>')
}
function sourcePage() {
  return group(sources.items.map((x,i) => '<div class="row">'+tile('sourceToggle:'+i,x.name,'',x.enabled?'开启':'关闭',x.enabled) +
    moves('source',i,sources.items.length)+'</div>').join('') || '<p>暂无来源</p>') +
    (sources.feature === 'Segments' ? '' : button('followOrder','恢复为服务器顺序'))
}
async function savePref(value) {
  config = await api('saveSetting',{key:editing.key,value:String(value)})
  message('已保存')
  if (screen === 'section') render()
  else go('section')
}
async function saveServer(key,value,extra = {}) {
  server = await api('saveServer',{server:server.server,key,value:String(value),...extra})
  if (key === 'move') config = await api('settings')
  if (screen === 'libraries') return loadLibraries()
  if (screen !== 'server') go('server')
  else render()
  message('已保存')
}
async function loadLibraries() {
  libraries = (await api('libraries',{server:server.server})).items
  if (screen === 'libraries') render()
  else go('libraries')
}
async function settingsAction(action,i) {
  switch (action) {
    case 'nav': return i === 2 ? openSettings() : go(i === 0 ? 'remote':'search')
    case 'import': case 'backup': case 'line': case 'custom': return go(action)
    case 'section': section = settingsLabels.section = groups()[i]; return go('section')
    case 'setting':
      editing = config.settings[i]
      if (editing.key === 'lan_log' && !editing.value && !confirm('开启后，局域网内的设备可查看电视日志。确认开启？')) return
      return editing.type === 'switch' ? savePref(!editing.value) : editSetting(editing)
    case 'option': return savePref(editing.options[i].id)
    case 'orderUp': case 'orderDown':
      order.splice(i+(action === 'orderUp'?-1:1),0,...order.splice(i,1))
      return render()
    case 'savePref':
      if (editing.type === 'order') return savePref(order.map(x=>x.id).join(','))
      if (editing.secret && !fieldValue('pref')) return message('请输入新值')
      return savePref(fieldValue('pref'))
    case 'clearPref': if (confirm('清除已保存的值？')) return savePref(''); return
    case 'quickDav': return openSettings({page:'webDav',server:config.servers[i].id})
    case 'server': return openSettings({server:config.servers[i].id})
    case 'serverUp': case 'serverDown': return saveServer('move',action === 'serverUp'?-1:1)
    case 'enabled': case 'fastest': return saveServer(action,!server[action])
    case 'sync': case 'pinyin': case 'ua': case 'profile':
      try { return await saveServer(action,i) } finally { if (screen === 'server') render() }
    case 'lineSelect': return saveServer('line','',{line:server.lines[i].id})
    case 'proxy': return saveServer('proxy',!server.lines[i].proxy,{line:server.lines[i].id})
    case 'addLine': return saveServer('addLine',fieldValue('address'),{name:fieldValue('lineName')})
    case 'saveCustom': return saveServer('custom',fieldValue('custom'))
    case 'libs': return loadLibraries()
    case 'home': case 'searchLib': {
      const key = action === 'home'?'home':'search'
      return saveServer(key,!libraries[i][key],{library:libraries[i].id})
    }
    case 'dav': return go('webDav')
    case 'removeDav': case 'saveDav': {
      const remove = action === 'removeDav'
      if (remove && !confirm('移除这台服务器的 WebDAV 映射？')) return
      server = await api('saveWebDav',{server:server.server,...(remove ? {remove:true} : {
        enabled:main.querySelector('#enabled').checked, prefix:fieldValue('prefix'),directory:fieldValue('directory'),
        username:fieldValue('username'),password:fieldValue('password')})})
      go('server')
      return message(remove?'已移除映射':'映射已保存')
    }
    case 'feature':
      sources = await api('sources',{feature:config.features[i].id})
      settingsLabels.sources = sources.label
      return go('sources')
    case 'followOrder':
      sources = await api('sources',{feature:sources.feature,reset:true})
      return render()
    case 'sourceToggle': case 'sourceUp': case 'sourceDown': {
      const item = sources.items[i]
      sources = await api('sources',{feature:sources.feature,id:item.id,...(action === 'sourceToggle'?
        {enabled:!item.enabled}:{move:action === 'sourceUp'?-1:1})})
      return render()
    }
  }
}
