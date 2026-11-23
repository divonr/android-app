/**
 * Where the chat's message list scrolls to while a reply streams — the web counterpart of the
 * Android chat's stable streaming list (ChatScreen.kt: the streaming bubble's height changes
 * are compensated, so what the user is reading never moves).
 *
 * Two rules:
 *  - a list that is at its bottom follows the reply ("pinned"); a list the user scrolled up in
 *    is left exactly where it is, however much text streams in below;
 *  - when streamed text is replaced by the saved messages it became (a different rendering,
 *    hence a different height), the reader is carried over to the same place in them.
 */

/** How close to the bottom (px) a scroll has to end for the list to follow the reply again. */
export const PIN_SLACK = 30

/**
 * Whether the list follows the bottom after a scroll event. Scrolling up — by any amount —
 * lets go of the bottom; reaching it again takes hold of it. [prevTop] is the scroll position
 * before the event, [distFromBottom] the distance left to the bottom after it.
 */
export function nextPinned(
  pinned: boolean,
  prevTop: number,
  top: number,
  distFromBottom: number,
): boolean {
  // (At the very bottom a smaller scrollTop is the content having shrunk, not the user)
  if (top < prevTop - 0.5 && distFromBottom > 1) return false
  if (distFromBottom <= PIN_SLACK) return true
  return pinned
}

/**
 * The list's tail, in scroll-content coordinates: the saved messages end at [messagesEnd];
 * below them the streaming bubble starts with the text that is already saved and only waits
 * for the reload that brings it as messages, down to [settledEnd] (= messagesEnd if there is
 * none); the text still streaming follows.
 */
export interface TailGeometry {
  messagesEnd: number
  settledEnd: number
}

/**
 * The scroll position that shows, after the tail changed from [prev] to [cur], what was shown
 * at [top] before. The change is a step of the hand-over of saved text: its messages arrived
 * above the bubble (messagesEnd grew), and/or the bubble dropped its copy (settledEnd moved up).
 */
export function handoffTop(top: number, prev: TailGeometry, cur: TailGeometry): number {
  // Reading above the tail: nothing above it changed
  if (top <= prev.messagesEnd) return top
  // Reading the text still streaming: it only moved with what changed above it
  if (top >= prev.settledEnd) return top + (cur.settledEnd - prev.settledEnd)
  // Reading the saved text: the messages that replaced it start where it started — same
  // place in them, in proportion to their height
  if (cur.messagesEnd > prev.messagesEnd) {
    const share = (top - prev.messagesEnd) / (prev.settledEnd - prev.messagesEnd)
    return prev.messagesEnd + share * (cur.messagesEnd - prev.messagesEnd)
  }
  return Math.min(top, cur.settledEnd)
}
