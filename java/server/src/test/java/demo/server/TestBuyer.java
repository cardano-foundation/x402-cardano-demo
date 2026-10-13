package demo.server;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.x402.core.client.SpendControls;
import org.x402.core.client.X402Client;
import org.x402.core.types.PaymentPayload;
import org.x402.core.types.PaymentRequired;
import org.x402.http.HeaderCodec;
import org.x402.mechanisms.cardano.CardanoConstants;
import org.x402.mechanisms.cardano.chain.CardanoWalletProvider;
import org.x402.mechanisms.cardano.chain.ProtocolParameters;
import org.x402.mechanisms.cardano.chain.WalletUtxo;
import org.x402.mechanisms.cardano.exact.client.ExactCardanoClientScheme;
import org.x402.mechanisms.cardano.signer.ClientCardanoSignerConfig;
import org.x402.mechanisms.cardano.signer.MnemonicClientCardanoSigner;

/**
 * Signs real preprod-shaped payments with the SDK's client, over a stub wallet. Each buyer spends
 * its own random UTxO, so every buyer's transaction is distinct. Nothing reaches a chain.
 */
final class TestBuyer {

  static final String MNEMONIC =
      "test walk nut penalty hip pave soap entry language right filter choice";

  private final X402Client client;

  TestBuyer() {
    String utxo = HexFormat.of().formatHex(randomBytes());
    CardanoWalletProvider wallet = new CardanoWalletProvider() {
      @Override
      public List<WalletUtxo> getAddressUtxos(String address, String network) {
        return List.of(
            new WalletUtxo(utxo, 0, address, BigInteger.valueOf(20_000_000), Map.of(), false),
            new WalletUtxo(utxo, 1, address, BigInteger.valueOf(5_000_000),
                Map.of(CardanoConstants.USDM_PREPROD_ASSET, BigInteger.valueOf(10_000_000)),
                false));
      }

      @Override
      public ProtocolParameters getProtocolParameters(String network) {
        return new ProtocolParameters(BigInteger.valueOf(4310), BigInteger.valueOf(44),
            BigInteger.valueOf(155381));
      }
    };
    MnemonicClientCardanoSigner signer = new MnemonicClientCardanoSigner(
        ClientCardanoSignerConfig.builder().mnemonic(MNEMONIC).network("cardano:preprod")
            .walletProvider(wallet).build());
    // As flow.ts does: allow exactly the demo's two prices.
    client = new X402Client().register("cardano:preprod", new ExactCardanoClientScheme(signer))
        .setSpendControls(SpendControls.builder().allowedAssets(List.of(
            new SpendControls.AllowedAsset("cardano:preprod", "lovelace", "2000000"),
            new SpendControls.AllowedAsset("cardano:preprod", CardanoConstants.USDM_PREPROD_ASSET,
                "100000"))).build());
  }

  private static byte[] randomBytes() {
    byte[] bytes = new byte[32];
    ThreadLocalRandom.current().nextBytes(bytes);
    return bytes;
  }

  PaymentPayload pay(String paymentRequiredHeader) {
    PaymentRequired required = HeaderCodec.decodePaymentRequired(paymentRequiredHeader);
    return client.createPaymentPayload(required);
  }
}
