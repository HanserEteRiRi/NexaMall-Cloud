// Classic script before the module and stylesheet. Only a single, short-lived handoff.
const takePcCallback = (() => {
  let pending
  const clear = () => { pending = undefined }
  if (location.pathname === '/callback') {
    pending = location.href
    history.replaceState(null, '', '/callback')
    addEventListener('pagehide', clear, { once: true })
    addEventListener('error', event => {
      if (event.target instanceof HTMLScriptElement) clear()
    }, true)
    setTimeout(clear, 30000)
  }
  return () => {
    const value = pending
    clear()
    return value
  }
})()
