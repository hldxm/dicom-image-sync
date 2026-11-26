// Anchor digit slots from the right, so 95 -> 96 animates only the units column.
export function digitColumns(value) {
  const chars = Array.from(String(value ?? '—'))
  let digit = 0
  return chars
    .reverse()
    .map((char, index) => ({
      key: /\d/.test(char) ? 'digit-' + digit++ : 'separator-' + index,
      char,
    }))
    .reverse()
}
