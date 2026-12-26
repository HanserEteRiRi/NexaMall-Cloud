import { it, expect } from 'vitest'
import { deviceText } from '../apps/account/devicesText'
import { credentialsText } from '../apps/account/credentialsText'
import { accountText } from '../apps/account/text'
import { isArea, isPage, portals } from '../apps/account/session'

it('keeps identity routes and return destinations within the three registered areas', () => {
  expect(isArea('toString')).toBe(false)
  expect(isArea('admin')).toBe(false)
  expect(isPage('buyer', 'invite')).toBe(false)
  expect(isPage('merchant', '//external')).toBe(false)
  expect(isPage('platform', 'register')).toBe(false)
  expect(Object.values(portals)).toEqual([9101, 9102, 9103].map(port => 'http://127.0.0.1:' + port))
})
it('supplies all identity labels in each supported language', () => {
  for (const dictionary of [accountText, deviceText, credentialsText]) {
    for (const copy of Object.values(dictionary)) {
      expect(Object.keys(copy).sort()).toEqual(Object.keys(dictionary.en).sort())
      expect(Object.values(copy).every(text => typeof text === 'string' && text.trim())).toBe(true)
    }
  }
})
