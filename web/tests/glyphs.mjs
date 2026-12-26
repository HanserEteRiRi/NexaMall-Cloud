// Run inside the tested document with its actual language and font fallback.
export async function distinctGlyphs(text) {
  await document.fonts.ready
  const font = getComputedStyle(document.querySelector('h1') ?? document.querySelector('.workspace') ?? document.body)
  const canvas = document.createElement('canvas')
  canvas.width = canvas.height = 96
  const ctx = canvas.getContext('2d', { willReadFrequently: true })
  ctx.font = font.fontWeight + ' 56px ' + font.fontFamily
  const pixels = glyph => {
    ctx.clearRect(0, 0, 96, 96)
    ctx.fillText(glyph, 8, 72)
    return ctx.getImageData(0, 0, 96, 96).data
  }
  const previous = [pixels('\u{10ffff}'), pixels('\uFFFD')]
  for (const glyph of text) {
    const image = pixels(glyph)
    if (!image.some(value => value > 0)) return false
    // A missing-font box or a repeated shape is not evidence of a rendered glyph.
    if (previous.some(other => !image.some((value, i) => value !== other[i]))) return false
    previous.push(image)
  }
  return true
}
