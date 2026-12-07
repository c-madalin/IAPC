package ro.iapc.rag.retrieval.pre;

import org.springframework.ai.vectorstore.filter.Filter;

/**
 * A metadata filter that {@link MetadataFilterParser} has validated. Only this object reaches the vector store, never
 * the strings from the request.
 *
 * @param expression the client's conditions, built with {@code FilterExpressionBuilder}
 * @param pinsVersion whether a condition is on {@code version}, in which case the search doesn't add
 *     {@code is_latest == true}
 */
public record MetadataFilter(Filter.Expression expression, boolean pinsVersion) {}
