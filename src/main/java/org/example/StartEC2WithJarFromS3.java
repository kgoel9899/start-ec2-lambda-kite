package org.example;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.*;

import java.util.Base64;

public class StartEC2WithJarFromS3 implements RequestHandler<Object, String> {

    private static final String AMI_ID = System.getenv("AMI_ID");
    private static final String INSTANCE_TYPE = System.getenv("INSTANCE_TYPE");
    private static final String S3_PATH = System.getenv("S3_PATH");
    private static final String S3_JAR_PATH = System.getenv("S3_JAR_PATH");
    /** s3:// path of the https keystore (kite-ui.p12). Leave unset to run the page on plain http. */
    private static final String S3_KEYSTORE_PATH = System.getenv("S3_KEYSTORE_PATH");
    private static final String KEY_NAME = System.getenv("KEY_NAME");
    private static final String SECURITY_GROUP_ID = System.getenv("SECURITY_GROUP_ID");
    private static final String[] SUBNET_IDS =
            new String[]{System.getenv("SUBNET_ID_A"),
                         System.getenv("SUBNET_ID_B"),
                         System.getenv("SUBNET_ID_C")};
    private static final String IAM_INSTANCE_PROFILE_ARN = System.getenv("IAM_INSTANCE_PROFILE_ARN");
    /**
     * Allocation ID (eipalloc-...) of the Elastic IP registered with Kite as the static IP.
     * Kite only accepts API orders from a registered IP, and every morning's instance would
     * otherwise get a new public IP. Leave unset to skip the association.
     */
    private static final String ELASTIC_IP_ALLOCATION_ID = System.getenv("ELASTIC_IP_ALLOCATION_ID");
    private static final long RUNNING_TIMEOUT_MILLIS = 120_000;
    private static final long POLL_MILLIS = 5_000;
    private static final Logger logger = LoggerFactory.getLogger(StartEC2WithJarFromS3.class);

    @Override
    public String handleRequest(Object input, Context context) {
        String userData = "#!/bin/bash\n" +
                "exec > /home/ec2-user/user-data.log 2>&1\n" +
                "set -x\n" +
                "dnf update -y\n" +
                "dnf install -y java-17-amazon-corretto-headless\n" +
                // The Kite key and secret, the page login and the https keystore password live in SSM
                // Parameter Store, not in the jar. start-app.sh reads them inside ec2-user's shell, so the
                // set -x trace above never prints their values. https is turned on only when the keystore
                // was downloaded, so a missing certificate never stops the day's trading.
                "cat << 'EOF' > /home/ec2-user/start-app.sh\n" +
                "#!/bin/bash\n" +
                "cd /home/ec2-user\n" +
                "param() { aws ssm get-parameter --region ap-south-1 --name \"$1\" --with-decryption --query Parameter.Value --output text 2>/dev/null; }\n" +
                "aws s3 cp --region ap-south-1 \"$1\" app.jar || exit 1\n" +
                "export KITE_API_KEY=$(param /kite/api-key)\n" +
                "export KITE_API_SECRET=$(param /kite/api-secret)\n" +
                "export KITE_UI_USERNAME=$(param /kite/ui-username)\n" +
                "export KITE_UI_PASSWORD=$(param /kite/ui-password)\n" +
                "if [ -n \"$2\" ] && aws s3 cp --region ap-south-1 \"$2\" kite-ui.p12; then\n" +
                "  export SERVER_SSL_ENABLED=true\n" +
                "  export SERVER_SSL_KEY_STORE=/home/ec2-user/kite-ui.p12\n" +
                "  export SERVER_SSL_KEY_STORE_TYPE=PKCS12\n" +
                "  export SERVER_SSL_KEY_STORE_PASSWORD=$(param /kite/tls-keystore-password)\n" +
                "fi\n" +
                "nohup java -Xmx1g -jar app.jar --spring.profiles.active=prod > app.log 2>&1 &\n" +
                "EOF\n" +
                "chmod +x /home/ec2-user/start-app.sh\n" +
                "chown ec2-user:ec2-user /home/ec2-user/start-app.sh\n" +
                "runuser -l ec2-user -c '/home/ec2-user/start-app.sh " + S3_JAR_PATH + " " + (S3_KEYSTORE_PATH == null ? "" : S3_KEYSTORE_PATH) + "'\n" +
                "\n" +
                "# Create shutdown script\n" +
                "cat << 'EOF' > /home/ec2-user/upload-log.sh\n" +
                "#!/bin/bash\n" +
                "DATE=$(date +%Y%m%d-%H%M%S)\n" +
                "BUCKET_PATH=" + S3_PATH + "/$DATE\n" +
                "aws s3 cp --region ap-south-1 /home/ec2-user/app.log $BUCKET_PATH/app.log\n" +
//                "aws s3 cp --region ap-south-1 /home/ec2-user/data.csv $BUCKET_PATH/data.csv\n" +
                "# Momentum strategy logs: momentum-trades.csv and momentum-events.log, plus\n" +
                "# whatever logback has already rolled over. Recursive so new files under logs/\n" +
                "# get picked up without touching this script.\n" +
                "if [ -d /home/ec2-user/logs ]; then\n" +
                "  aws s3 cp --recursive --region ap-south-1 /home/ec2-user/logs $BUCKET_PATH/logs\n" +
                "fi\n" +
                "EOF\n" +
                "chmod +x /home/ec2-user/upload-log.sh\n" +
                "\n" +
                "# Register systemd shutdown service\n" +
                "cat << 'EOF' > /etc/systemd/system/upload-log.service\n" +
                "[Unit]\n" +
                "Description=Upload app.log and momentum logs to S3 on shutdown\n" +
                "DefaultDependencies=no\n" +
                "Before=shutdown.target\n" +
                "\n" +
                "[Service]\n" +
                "Type=oneshot\n" +
                "ExecStart=/home/ec2-user/upload-log.sh\n" +
                "RemainAfterExit=true\n" +
                "\n" +
                "[Install]\n" +
                "WantedBy=shutdown.target\n" +
                "EOF\n" +
                "systemctl enable upload-log.service\n";

        String base64UserData = Base64.getEncoder().encodeToString(userData.getBytes());

        try (Ec2Client ec2 = Ec2Client.builder().region(Region.AP_SOUTH_1).build()) {
            for(String subnetId : SUBNET_IDS) {
                try {
                    RunInstancesResponse response = ec2.runInstances(RunInstancesRequest.builder()
                            .imageId(AMI_ID)
                            .instanceType(INSTANCE_TYPE)
                            .keyName(KEY_NAME)
                            .securityGroupIds(SECURITY_GROUP_ID)
                            .subnetId(subnetId)
                            .iamInstanceProfile(IamInstanceProfileSpecification.builder()
                                    .arn(IAM_INSTANCE_PROFILE_ARN).build())
                            .userData(base64UserData)
                            .minCount(1)
                            .maxCount(1)
                            .tagSpecifications(TagSpecification.builder()
                                    .resourceType(ResourceType.INSTANCE)
                                    .tags(Tag.builder().key("CreatedFor").value("Kite").build(),
                                            Tag.builder().key("Name").value("ec2-kite").build())
                                    .build())
                            .build());

                    String instanceId = response.instances().get(0).instanceId();
                    DescribeInstancesResponse describeResponse = ec2.describeInstances(
                            DescribeInstancesRequest.builder()
                                    .instanceIds(instanceId)
                                    .build()
                    );
                    Instance instance = describeResponse.reservations()
                            .get(0)
                            .instances()
                            .get(0);
                    String az = instance.placement().availabilityZone();
                    String started = "Started EC2 instance with ID: " + instanceId +
                            " in subnet: " + subnetId +
                            " (AZ: " + az + ")";
                    logger.info(started);
                    // Outside the per-subnet retry on purpose: the instance is already running,
                    // and a failed association must not launch a second one.
                    return started + attachElasticIp(ec2, instanceId);
                } catch (Ec2Exception e) {
                    logger.error(
                            "EC2 launch failed in subnet {} due to an error: {}",
                            subnetId,
                            e.awsErrorDetails() != null
                            ? e.awsErrorDetails().errorMessage()
                            : e.getMessage());
                }
            }
        }
        throw new RuntimeException("EC2 launch failed entirely");
    }

    /**
     * Attaches the static Elastic IP once the instance is running (AWS refuses it while the
     * instance is pending). The app only starts after user data has updated packages and
     * installed Java, so the IP is in place before it opens any connection to Kite.
     * Never throws: the instance stays up even if the IP could not be attached.
     */
    private String attachElasticIp(Ec2Client ec2, String instanceId) {
        if (ELASTIC_IP_ALLOCATION_ID == null || ELASTIC_IP_ALLOCATION_ID.isBlank()) {
            logger.warn("ELASTIC_IP_ALLOCATION_ID is not set; the instance keeps a random public IP and Kite will refuse orders from it");
            return ", no Elastic IP configured";
        }
        try {
            long deadline = System.currentTimeMillis() + RUNNING_TIMEOUT_MILLIS;
            InstanceStateName state = InstanceStateName.PENDING;
            while (System.currentTimeMillis() < deadline) {
                state = ec2.describeInstances(DescribeInstancesRequest.builder().instanceIds(instanceId).build())
                        .reservations().get(0).instances().get(0).state().name();
                if (state == InstanceStateName.RUNNING) break;
                if (state != InstanceStateName.PENDING) {
                    logger.error("Instance {} is {} instead of running; not attaching the Elastic IP", instanceId, state);
                    return ", Elastic IP NOT attached (instance " + state + ")";
                }
                Thread.sleep(POLL_MILLIS);
            }
            if (state != InstanceStateName.RUNNING) {
                logger.error("Instance {} was not running after {} s; not attaching the Elastic IP", instanceId, RUNNING_TIMEOUT_MILLIS / 1000);
                return ", Elastic IP NOT attached (instance still pending)";
            }
            AssociateAddressResponse assoc = ec2.associateAddress(AssociateAddressRequest.builder()
                    .allocationId(ELASTIC_IP_ALLOCATION_ID)
                    .instanceId(instanceId)
                    .allowReassociation(true)   // take it over from yesterday's instance if it is still attached
                    .build());
            String ip = ec2.describeAddresses(DescribeAddressesRequest.builder()
                            .allocationIds(ELASTIC_IP_ALLOCATION_ID).build())
                    .addresses().get(0).publicIp();
            logger.info("Attached Elastic IP {} ({}) to {}, association {}", ip, ELASTIC_IP_ALLOCATION_ID, instanceId, assoc.associationId());
            return ", Elastic IP " + ip + " attached";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ", Elastic IP NOT attached (interrupted)";
        } catch (Exception e) {
            logger.error("Could not attach Elastic IP {} to {}: {}", ELASTIC_IP_ALLOCATION_ID, instanceId, e.getMessage());
            return ", Elastic IP NOT attached: " + e.getMessage();
        }
    }
}