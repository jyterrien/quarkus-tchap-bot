package fr.gouv.tchap.quarkus.deployment;

import io.quarkus.builder.item.SimpleBuildItem;

/**
 * Build item marqueur : indique que l'extension Tchap Bot est active dans le
 * build. D'autres extensions peuvent en dépendre pour augmenter l'intégration.
 *
 * <p>
 * Il ne dit rien du chiffrement : {@code quarkus.tchap.crypto.enabled} est une
 * propriété du runtime, que le build ne peut pas connaître.
 */
public final class TchapFeatureBuildItem extends SimpleBuildItem {

	public TchapFeatureBuildItem() {
	}
}
