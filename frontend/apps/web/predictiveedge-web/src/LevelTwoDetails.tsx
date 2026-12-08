import { LevelTwoReview } from './analysisHistory';

export function LevelTwoDetails({ review }: { review: LevelTwoReview }) {
  return <>
    <p><strong>{review.recommendation}</strong> · Confidence {review.confidencePercent}% · {review.modelId}</p>
    <p>{review.rationale}</p>
    {review.enhancements.length > 0 && <><h4>Review findings</h4><ul>{review.enhancements.map((item, index) => <li key={index}>{item}</li>)}</ul></>}
    {review.risks.length > 0 && <><h4>Risks</h4><ul>{review.risks.map((item, index) => <li key={index}>{item}</li>)}</ul></>}
  </>;
}
