function pattern(query:string) {
  const term=query.trim()
  return term?new RegExp('('+term.replace(/[.*+?^${}()|[\]\\]/g,'\\$&')+')','iu'):undefined
}

export function dialogueMatches(lines:{text:string}[],query:string) {
  const match=pattern(query)
  const indices:number[]=[]
  if (match) {
    for (const [index,line] of lines.entries()) {
      if (match.test(line.text)) {
        indices.push(index)
      }
    }
  }
  return indices
}

export function highlightDialogue(text:string,query:string) {
  const match=pattern(query)
  return match?text.split(match):[text]
}
