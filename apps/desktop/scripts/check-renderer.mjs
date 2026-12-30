import { readdirSync, readFileSync } from 'node:fs'
import { join, posix } from 'node:path'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'
import { parse } from 'vue/compiler-sfc'

const root=fileURLToPath(new URL('../src/',import.meta.url))
const files=new Set(readdirSync(root,{recursive:true}).map(name=>name.replaceAll('\\','/'))
  .filter(name=>/\.(ts|vue|css)$/.test(name)))
const graph=new Map()
const errors=new Set()

/** Vue 只解析两个脚本块，不把模板内的文字误识别为依赖。 */
function script(file) {
  const code=readFileSync(join(root,file),'utf8')
  if (!file.endsWith('.vue')) {
    return code
  }
  const {descriptor,errors:issues}=parse(code,{filename:file})
  for (const issue of issues) {
    errors.add(file+': '+issue)
  }
  return [descriptor.script?.content,descriptor.scriptSetup?.content].filter(Boolean).join('\n')
}

/** 按 Vite 的桌面别名和文件系统大小写解析项目内模块。 */
function resolve(file,source) {
  if (!source.startsWith('.') && !source.startsWith('@/')) {
    return
  }
  const target=source.startsWith('@/')?source.slice(2):posix.join(posix.dirname(file),source)
  if (target.startsWith('../')) {
    return
  }
  const resolved=[target,target+'.ts',target+'/index.ts'].find(path=>files.has(path))
  if (!resolved) {
    errors.add(file+': missing '+source)
  }
  return resolved
}

/** 公共层不能反向依赖页面；模型的运行时依赖不允许落到视图或组合函数。 */
function checkBoundary(file,target) {
  if (/^(shared|components|i18n)\//.test(file) && /^(features|desktop|views|router)\//.test(target)) {
    errors.add(file+' -> '+target+': shared layer depends on a feature')
  }
  if (file.includes('/model/') && (target.endsWith('.vue') || /\/(composables|stores)\//.test(target))) {
    errors.add(file+' -> '+target+': model depends on UI or store')
  }
}

/** 类型引用不生成运行时依赖；动态路由单独校验路径，不视为同步循环。 */
function dependencies(file) {
  const targets=new Set()
  const source=ts.createSourceFile(file,script(file),ts.ScriptTarget.Latest,false,ts.ScriptKind.TS)
  /** 遍历语法树中的模块声明，包含顶部注册的懒加载函数。 */
  function visit(node) {
    if (ts.isCallExpression(node) && node.expression.kind===ts.SyntaxKind.ImportKeyword &&
        node.arguments.length && ts.isStringLiteral(node.arguments[0])) {
      resolve(file,node.arguments[0].text)
    }
    if ((ts.isImportDeclaration(node) || ts.isExportDeclaration(node)) && node.moduleSpecifier) {
      const target=resolve(file,node.moduleSpecifier.text)
      const clause=node.importClause
      const bindings=clause?.namedBindings
      const typesOnly=node.isTypeOnly || clause?.isTypeOnly || (!clause?.name && bindings &&
        ts.isNamedImports(bindings) && bindings.elements.length && bindings.elements.every(entry=>entry.isTypeOnly))
      if (target && !typesOnly) {
        checkBoundary(file,target)
        targets.add(target)
      }
    }
    ts.forEachChild(node,visit)
  }
  visit(source)
  return targets
}

/** 只报告闭环本身，避免把所有上游入口重复列为问题。 */
function visitGraph(file,stack,done) {
  if (stack.includes(file)) {
    errors.add('cycle: '+stack.slice(stack.indexOf(file)).concat(file).join(' -> '))
    return
  }
  if (done.has(file)) {
    return
  }
  done.add(file)
  for (const next of graph.get(file)??[]) {
    visitGraph(next,[...stack,file],done)
  }
}

for (const file of files) {
  if (!file.includes('/') && !['App.vue','main.ts'].includes(file)) {
    errors.add('Unexpected root file: '+file)
  }
  if (file.endsWith('.vue') && file!=='App.vue' && !/^(views|components|features\/[^/]+\/components)\//.test(file)) {
    errors.add('Misplaced component: '+file)
  }
  if (!file.endsWith('.css') && !file.endsWith('.test.ts')) {
    graph.set(file,dependencies(file))
  }
}
const done=new Set()
for (const file of graph.keys()) {
  visitGraph(file,[],done)
}
if (errors.size) {
  throw new Error([...errors].join('\n'))
}
