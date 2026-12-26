export function selectGateway(port) {
  if (port === undefined) port = '9080'
  if (port !== '9080' && port !== '9082') {
    throw new Error('PC_GATEWAY_PORT must be 9080 or 9082')
  }
  return 'http://127.0.0.1:' + port
}

export const gatewayOrigin = selectGateway(process.env.PC_GATEWAY_PORT)
