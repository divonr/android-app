import { describe, it, expect } from 'vitest'
import { handoffTop, nextPinned, PIN_SLACK } from '../utils/chatScroll'
import { EMPTY_STREAM, endStream, isEmptySegment } from '../utils/streamState'

describe('nextPinned', () => {
  it('lets go of the bottom as soon as the user scrolls up', () => {
    expect(nextPinned(true, 500, 495, 5)).toBe(false)
  })

  it('takes hold of the bottom again when a scroll down ends near it', () => {
    expect(nextPinned(false, 300, 480, PIN_SLACK)).toBe(true)
    expect(nextPinned(false, 300, 400, PIN_SLACK + 50)).toBe(false)
  })

  it('stays pinned when the content shrinks under a list at its bottom', () => {
    expect(nextPinned(true, 500, 420, 0)).toBe(true)
  })

  it('keeps following while a scroll down has not reached the growing end yet', () => {
    expect(nextPinned(true, 300, 350, 200)).toBe(true)
  })
})

describe('handoffTop', () => {
  // 1000px of messages, then 400px of saved text in the bubble, then the text still streaming
  const before = { messagesEnd: 1000, settledEnd: 1400 }
  // The saved text arrived as 600px of messages; the bubble still holds its copy
  const arrived = { messagesEnd: 1600, settledEnd: 2000 }
  // The bubble dropped its copy
  const dropped = { messagesEnd: 1600, settledEnd: 1600 }

  it('leaves a reader above the tail alone', () => {
    expect(handoffTop(700, before, arrived)).toBe(700)
    expect(handoffTop(700, arrived, dropped)).toBe(700)
  })

  it('carries a reader of the saved text to the same place in its messages', () => {
    const top = handoffTop(1200, before, arrived) // half way through
    expect(top).toBe(1300)
    expect(handoffTop(top, arrived, dropped)).toBe(1300)
  })

  it('keeps a reader of the still-streaming text on it through both steps', () => {
    const top = handoffTop(1500, before, arrived) // 100px into the streaming text
    expect(top).toBe(2100)
    expect(handoffTop(top, arrived, dropped)).toBe(1700)
  })

  it('handles both steps at once', () => {
    expect(handoffTop(1200, before, dropped)).toBe(1300)
    expect(handoffTop(1500, before, dropped)).toBe(1700)
  })

  it('changes nothing when the tail did not change', () => {
    expect(handoffTop(1200, before, before)).toBe(1200)
  })
})

describe('endStream', () => {
  it('settles the last text and marks the stream as ended', () => {
    const s = endStream({ ...EMPTY_STREAM, streaming: true, partialText: 'Hello' }, 7)
    expect(s.ended).toBe(true)
    expect(s.settled).toEqual([expect.objectContaining({ id: 7, partialText: 'Hello' })])
    expect(isEmptySegment(s)).toBe(true)
  })
})
